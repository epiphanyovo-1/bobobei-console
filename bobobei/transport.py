"""设备传输层：模拟设备 / 本机蓝牙(bleak) / 浏览器 Web Bluetooth 桥。

BLE 协议细节与实测经验来自社区逆向项目；本模块只负责把 12 字节帧可靠地写到
0000ee03-...，不做任何高层业务判断。
"""

from __future__ import annotations

import abc
import asyncio
import logging
from collections import deque
from typing import Any, Awaitable, Callable

from .config import Settings
from .protocol import (
    DEVICE_NAME_PREFIX,
    INIT_FRAME,
    MOTORS,
    NOTIFY_CHAR_UUID,
    WRITE_CHAR_UUID,
    build_frame,
)

log = logging.getLogger("bobobei.transport")


class TransportError(RuntimeError):
    """传输层错误（未连接、写入失败等）。"""


StatusCallback = Callable[[str | None], None]
SendJson = Callable[[dict[str, Any]], Awaitable[None]]


class Transport(abc.ABC):
    needs_keepalive: bool = True

    def __init__(self) -> None:
        self.connected: bool = False
        self.device_name: str | None = None
        self.address: str | None = None
        self.on_status_change: StatusCallback | None = None

    @abc.abstractmethod
    async def connect(self, target: str | None = None) -> None: ...

    @abc.abstractmethod
    async def disconnect(self) -> None: ...

    @abc.abstractmethod
    async def write(self, motor: str, level: int) -> None: ...

    async def scan(self, timeout: float = 5.0) -> list[dict[str, Any]]:
        return []

    def info(self) -> dict[str, Any]:
        return {"connected": bool(self.connected), "name": self.device_name, "address": self.address}


class SimulatedTransport(Transport):
    """无硬件调试用：记录每次写入的帧，方便开发 UI / 声控 / 远程链路。"""

    def __init__(self, connected: bool = True) -> None:
        super().__init__()
        self.connected = connected
        self.device_name = "模拟啵啵贝 Pro"
        self.address = "SIM:00:00:00:00:00"
        self.writes: deque[dict[str, Any]] = deque(maxlen=600)
        self.device_state: dict[str, int] = {m: 0 for m in MOTORS}
        self.fail_motors: set[str] = set()  # 测试 / 故障演练：让指定通道写入失败

    async def connect(self, target: str | None = None) -> None:
        self.connected = True
        self.device_name = "模拟啵啵贝 Pro"
        self.address = "SIM:00:00:00:00:00"

    async def disconnect(self) -> None:
        self.connected = False

    async def write(self, motor: str, level: int) -> None:
        if not self.connected:
            raise TransportError("模拟设备未连接")
        if motor in self.fail_motors:
            raise TransportError("模拟写入失败")
        frame = build_frame(motor, level)
        self.writes.append({"motor": motor, "level": int(round(level)), "frame": frame.hex(" ").upper()})
        self.device_state[motor] = int(round(level))
        await asyncio.sleep(0)


class BleakTransport(Transport):
    """通过 bleak 在运行服务的电脑上直接持有 BLE 连接（Windows / macOS / Linux）。"""

    def __init__(self, settings: Settings) -> None:
        super().__init__()
        self.settings = settings
        self._client: Any | None = None
        self._write_lock = asyncio.Lock()
        self._response = False
        self._notify_seen: list[str] = []
        self.scanning = False

    # ---------------------------------------------------------------- 扫描
    async def scan(self, timeout: float = 5.0) -> list[dict[str, Any]]:
        from bleak import BleakScanner

        self.scanning = True
        try:
            found = await BleakScanner.discover(timeout=timeout)
        finally:
            self.scanning = False
        out: list[dict[str, Any]] = []
        for dev in found:
            name = dev.name or ""
            rssi = getattr(dev, "rssi", None)
            if rssi is None:
                adv = getattr(dev, "advertisement_data", None)
                rssi = getattr(adv, "rssi", None)
            out.append({
                "name": name,
                "address": dev.address,
                "rssi": rssi,
                "likely": name.upper().startswith(DEVICE_NAME_PREFIX),
            })
        # 把疑似目标排在前面，其余仍列出供调试
        out.sort(key=lambda d: (0 if d["likely"] else 1, -(d["rssi"] if isinstance(d["rssi"], (int, float)) else -999)))
        return out

    # ---------------------------------------------------------------- 连接
    def _on_disconnect(self, client: Any) -> None:
        if self._client is not client:
            return
        was_connected = self.connected
        self.connected = False
        log.warning("BLE 链路断开（was_connected=%s）", was_connected)
        if was_connected and self.on_status_change is not None:
            try:
                self.on_status_change("蓝牙链路意外断开")
            except Exception:  # noqa: BLE001
                log.exception("状态回调失败")

    def _on_notify(self, _sender: Any, data: bytearray) -> None:
        text = bytes(data).hex(" ").upper()
        self._notify_seen.append(text)
        self._notify_seen = self._notify_seen[-20:]
        log.debug("notify: %s", text)

    async def connect(self, target: str | None = None) -> None:
        from bleak import BleakClient, BleakScanner

        if self.connected and self._client is not None:
            return

        device = None
        if target:
            client = BleakClient(target, disconnected_callback=self._on_disconnect, timeout=20.0)
            address = target
            name = DEVICE_NAME_PREFIX
        else:
            device = await BleakScanner.find_device_by_filter(
                lambda d, _adv: (d.name or "").upper().startswith(DEVICE_NAME_PREFIX),
                timeout=12.0,
            )
            if device is None:
                raise TransportError(
                    "未找到广播名以 SOSEXY 开头的设备。请确认玩具已开机、未被官方 App 或其他蓝牙页面占用，并在蓝牙范围内"
                )
            client = BleakClient(device, disconnected_callback=self._on_disconnect, timeout=20.0)
            address = device.address
            name = device.name or DEVICE_NAME_PREFIX

        try:
            await client.connect()
        except Exception as exc:  # noqa: BLE001
            raise TransportError(f"蓝牙连接失败: {exc}") from exc

        try:
            # 与社区实现一致：特征支持 write-with-response 时用 response=True，否则用无响应写
            props: list[str] = []
            try:
                char = client.services.get_characteristic(WRITE_CHAR_UUID)
                if char is not None:
                    props = list(char.properties or [])
            except Exception:  # noqa: BLE001
                pass
            if self.settings.write_response == "on":
                self._response = True
            elif self.settings.write_response == "off":
                self._response = False
            else:
                self._response = "write" in props

            try:
                await client.start_notify(NOTIFY_CHAR_UUID, self._on_notify)
            except Exception as exc:  # noqa: BLE001
                log.debug("通知订阅失败（不影响控制）: %s", exc)

            if self.settings.init_frame:
                try:
                    await client.write_gatt_char(WRITE_CHAR_UUID, INIT_FRAME, response=self._response)
                except Exception as exc:  # noqa: BLE001
                    log.warning("握手帧发送失败（忽略）: %s", exc)
        except Exception:
            try:
                await client.disconnect()
            except Exception:  # noqa: BLE001
                pass
            raise

        self._client = client
        self.address = address
        self.device_name = name
        self.connected = True
        log.info("BLE 已连接: %s (%s), write_response=%s", name, address, self._response)

    async def disconnect(self) -> None:
        client = self._client
        self._client = None
        self.connected = False
        # 先清 _client，_on_disconnect 会把它当作预期内断开而不再回调
        if client is not None:
            try:
                if client.is_connected:
                    await client.disconnect()
            except Exception as exc:  # noqa: BLE001
                log.debug("断开 BLE 时出错: %s", exc)

    # ---------------------------------------------------------------- 写入
    async def write(self, motor: str, level: int) -> None:
        frame = build_frame(motor, level)
        async with self._write_lock:
            client = self._client
            if client is None or not self.connected or not client.is_connected:
                raise TransportError("设备未连接")
            try:
                await client.write_gatt_char(WRITE_CHAR_UUID, frame, response=self._response)
            except Exception as first:  # noqa: BLE001
                # 某些固件/适配器只接受另一种写入方式：切换一次再试
                try:
                    await client.write_gatt_char(WRITE_CHAR_UUID, frame, response=not self._response)
                    self._response = not self._response
                except Exception as second:  # noqa: BLE001
                    raise TransportError(f"写入失败: {second}") from first
            if self.settings.inter_frame_delay > 0:
                await asyncio.sleep(self.settings.inter_frame_delay)


class WebBridgeTransport(Transport):
    """web 模式：BLE 由浏览器页面（Web Bluetooth）持有，服务端只转发马达指令。"""

    needs_keepalive = False

    def __init__(self) -> None:
        super().__init__()
        self.send_json: SendJson | None = None

    async def connect(self, target: str | None = None) -> None:
        raise TransportError("web 模式请打开蓝牙桥接页面，由页面完成设备连接")

    async def disconnect(self) -> None:
        sender = self.send_json
        if sender is not None:
            try:
                await sender({"type": "bridge_disconnect"})
            except Exception:  # noqa: BLE001
                pass

    async def write(self, motor: str, level: int) -> None:
        sender = self.send_json
        if not self.connected or sender is None:
            raise TransportError("蓝牙桥未连接")
        try:
            await sender({"type": "bridge_write", "motor": motor, "level": int(round(level))})
        except Exception as exc:  # noqa: BLE001
            raise TransportError(f"发送到蓝牙桥失败: {exc}") from exc


def make_transport(settings: Settings) -> Transport:
    if settings.mode == "simulate":
        return SimulatedTransport(connected=True)
    if settings.mode == "ble":
        return BleakTransport(settings)
    return WebBridgeTransport()
