"""三马达控制器：限幅、变更检测、原子 seq 写入、归零与保活。"""

from __future__ import annotations

import asyncio
import logging

from .protocol import MOTORS, clamp_level
from .transport import Transport, TransportError

log = logging.getLogger("bobobei.engine")


class MotorController:
    """持有「期望强度」与「已写入强度」，所有 BLE 写操作串行执行。"""

    def __init__(self, transport: Transport, caps: dict[str, int]):
        self.transport = transport
        self.caps = {m: int(caps.get(m, 0)) for m in MOTORS}
        self.levels: dict[str, int] = {m: 0 for m in MOTORS}
        self.applied: dict[str, int | None] = {m: 0 for m in MOTORS}
        self._lock = asyncio.Lock()

    # ------------------------------------------------------------------ 内部
    async def _write_locked(self, motor: str, level: int) -> None:
        await self.transport.write(motor, level)
        self.applied[motor] = level

    # ------------------------------------------------------------------ 状态
    def snapshot(self) -> dict[str, int]:
        return {m: self.levels[m] for m in MOTORS}

    def mark_disconnected(self) -> None:
        """链路断开 / 写入故障：只清本地状态，不尝试写（无法保证送达）。"""
        for m in MOTORS:
            self.levels[m] = 0
            self.applied[m] = 0

    # ------------------------------------------------------------------ 操作
    async def reset_after_connect(self) -> None:
        """新连接建立后强制把三路归零，确保不知道设备历史状态时也安全。"""
        async with self._lock:
            for m in MOTORS:
                self.levels[m] = 0
                self.applied[m] = None
            if not self.transport.connected:
                raise TransportError("设备未连接")
            for m in MOTORS:
                await self._write_locked(m, 0)

    async def set_level(self, motor: str, level: object, caps: dict[str, int] | None = None) -> int:
        if motor not in MOTORS:
            raise ValueError(f"未知马达: {motor!r}")
        limit_map = caps or self.caps
        value = clamp_level(level, limit_map.get(motor, 0))
        async with self._lock:
            if not self.transport.connected:
                raise TransportError("设备未连接")
            self.levels[motor] = value
            if self.applied.get(motor) != value:
                await self._write_locked(motor, value)
        return value

    async def set_levels(self, values: dict[str, object], caps: dict[str, int] | None = None) -> bool:
        """批量设置（声控帧用）。返回期望状态是否发生变化。"""
        limit_map = caps or self.caps
        validated: dict[str, int] = {}
        for motor, raw in values.items():
            if motor not in MOTORS:
                continue
            validated[motor] = clamp_level(raw, limit_map.get(motor, 0))
        if not validated:
            return False
        async with self._lock:
            if not self.transport.connected:
                raise TransportError("设备未连接")
            changed = any(self.levels[m] != v for m, v in validated.items())
            # 先更新期望状态，再按固定顺序下发脏通道
            for m, v in validated.items():
                self.levels[m] = v
            for m in MOTORS:
                if m in validated and self.applied.get(m) != validated[m]:
                    await self._write_locked(m, validated[m])
            return changed

    async def stop_all(self) -> list[str]:
        """立即给三路写 0。即使已跟踪为 0 也会强制重发；返回错误文本列表。"""
        errors: list[str] = []
        async with self._lock:
            for m in MOTORS:
                self.levels[m] = 0
            if not self.transport.connected:
                for m in MOTORS:
                    self.applied[m] = 0
                return errors
            for m in MOTORS:
                try:
                    await self._write_locked(m, 0)
                except Exception as exc:  # noqa: BLE001 - 逐路尝试，不能因一路失败放弃其余两路
                    self.applied[m] = None
                    errors.append(f"{m}: {exc}")
        return errors

    async def keepalive(self) -> None:
        """同值重发三路当前强度：兼作心跳，避免设备约 60s 闲置断连。"""
        if not self.transport.connected:
            return
        async with self._lock:
            for m in MOTORS:
                if not self.transport.connected:
                    break
                await self._write_locked(m, self.levels[m])
