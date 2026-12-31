"""aiohttp 服务：静态页面 + HTTP API + WebSocket 实时控制 / 远程同步 / 声控租约。"""

from __future__ import annotations

import asyncio
import contextlib
import json
import logging
import secrets
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from aiohttp import WSMsgType, web

from .config import Settings
from .desktop_games import GAMES, GameConfigStore
from .desktop_update import DesktopUpdateManager
from .engine import MotorController
from .protocol import MOTORS, clamp_level
from .transport import TransportError, make_transport

log = logging.getLogger("bobobei.server")

STATIC_DIR = Path(__file__).with_name("static")
DESKTOP_DIR = Path(__file__).with_name("desktop")
MAX_WS_MSG = 8192
MAX_INVITES = 20
MAX_INVITE_MINUTES = 1440


class ApiError(Exception):
    def __init__(self, status: int, message: str, code: str = "error") -> None:
        super().__init__(message)
        self.status = status
        self.message = message
        self.code = code


@web.middleware
async def api_error_middleware(request: web.Request, handler: Any) -> web.StreamResponse:
    try:
        return await handler(request)
    except ApiError as exc:
        return web.json_response({"ok": False, "error": exc.message, "code": exc.code}, status=exc.status)
    except web.HTTPException as exc:
        if request.path.startswith("/api/"):
            return web.json_response({"ok": False, "error": exc.reason or "请求失败", "code": f"http_{exc.status}"}, status=exc.status)
        raise


@dataclass(eq=False)
class Client:
    ws: web.WebSocketResponse
    client_id: str
    role: str  # owner / guest
    name: str
    guest_token: str | None = None
    last_reject_at: float = 0.0
    last_pong: float = 0.0


def _clean_name(raw: Any, fallback: str) -> str:
    if not isinstance(raw, str):
        return fallback
    cleaned = "".join(ch for ch in raw if ch.isprintable() and ch not in '<>"\'`\\').strip()
    cleaned = cleaned[:16]
    return cleaned or fallback


def _ok(**payload: Any) -> web.Response:
    return web.json_response({"ok": True, **payload})


async def _read_json(request: web.Request, optional: bool = False) -> dict[str, Any]:
    raw = await request.read()
    if not raw:
        if optional:
            return {}
        raise ApiError(400, "缺少 JSON 请求体", "bad_request")
    try:
        data = json.loads(raw)
    except (ValueError, UnicodeDecodeError):
        raise ApiError(400, "请求体不是合法 JSON", "bad_request") from None
    if not isinstance(data, dict):
        raise ApiError(400, "请求体必须是 JSON 对象", "bad_request")
    return data


class Studio:
    def __init__(self, settings: Settings) -> None:
        self.settings = settings
        self.owner_token = settings.owner_token or secrets.token_urlsafe(12)
        self.transport = make_transport(settings)
        self.engine = MotorController(self.transport, settings.caps())
        self.clients: set[Client] = set()
        self.invites: dict[str, dict[str, Any]] = {}
        self.audio_owner: str | None = None
        self.audio_by: str | None = None
        self.audio_deadline: float = 0.0
        self.desktop_mode: str | None = None
        self.desktop_deadline: float = 0.0
        self.game_configs = GameConfigStore()
        self.desktop_updater = DesktopUpdateManager()
        self.desktop_exit_callback: Any = None
        self.device_warning: str | None = None
        self._control_lock = asyncio.Lock()
        self._broadcast_lock = asyncio.Lock()
        self._scan_lock = asyncio.Lock()
        self._cleanup_tasks: set[asyncio.Task[Any]] = set()
        self._bridge_ws: web.WebSocketResponse | None = None
        self._watchdog_task: asyncio.Task[None] | None = None
        self._keepalive_task: asyncio.Task[None] | None = None
        self._last_guest_sweep = 0.0
        self.transport.on_status_change = self._transport_changed

        if settings.mode == "web":
            self.transport.connected = False
            self.engine.mark_disconnected()

        self.app = web.Application(middlewares=[api_error_middleware], client_max_size=64 * 1024)
        router = self.app.router
        router.add_get("/", self._index)
        router.add_get("/bridge.html", self._bridge_page)
        router.add_get("/desktop", self._desktop_page)
        router.add_get("/desktop/", self._desktop_page)
        router.add_static("/desktop-assets", DESKTOP_DIR, show_index=True, follow_symlinks=False)
        router.add_get("/favicon.ico", self._favicon)
        router.add_static("/static", STATIC_DIR, show_index=False, follow_symlinks=False)
        router.add_get("/api/state", self._api_state)
        router.add_post("/api/scan", self._api_scan)
        router.add_post("/api/connect", self._api_connect)
        router.add_post("/api/disconnect", self._api_disconnect)
        router.add_post("/api/stop", self._api_stop)
        router.add_get("/api/invites", self._api_invites)
        router.add_post("/api/invite", self._api_invite)
        router.add_post("/api/invites/revoke", self._api_invite_revoke)
        router.add_post("/api/desktop/start", self._api_desktop_start)
        router.add_post("/api/desktop/output", self._api_desktop_output)
        router.add_post("/api/desktop/stop", self._api_desktop_stop)
        router.add_get("/api/desktop/game-config", self._api_desktop_game_config_get)
        router.add_post("/api/desktop/game-config", self._api_desktop_game_config_set)
        router.add_get("/api/desktop/update/check", self._api_desktop_update_check)
        router.add_post("/api/desktop/update/download", self._api_desktop_update_download)
        router.add_get("/api/desktop/update/status", self._api_desktop_update_status)
        router.add_post("/api/desktop/update/apply", self._api_desktop_update_apply)
        router.add_get("/ws", self._ws)
        self.app.on_startup.append(self._on_startup)
        self.app.on_cleanup.append(self._on_cleanup)
        self.app[STUDIO_KEY] = self

    # ================================================================ 生命周期
    async def _on_startup(self, _app: web.Application) -> None:
        self._watchdog_task = asyncio.create_task(self._watchdog_loop(), name="bobobei-watchdog")
        if self.settings.keepalive_interval > 0:
            self._keepalive_task = asyncio.create_task(self._keepalive_loop(), name="bobobei-keepalive")
        if self.settings.open_browser:
            loop = asyncio.get_running_loop()
            url = f"http://localhost:{self.settings.port}/?token={self.owner_token}"
            loop.call_later(0.8, lambda: __import__("webbrowser").open(url))
        if self.settings.mode == "simulate":
            log.info("模拟设备已就绪（不会发送真实蓝牙指令）")
        elif self.settings.mode == "web":
            log.info("web 模式：请打开 /bridge.html 用浏览器连接蓝牙玩具")

    async def _on_cleanup(self, _app: web.Application) -> None:
        for task in (self._watchdog_task, self._keepalive_task):
            if task is not None:
                task.cancel()
                with contextlib.suppress(asyncio.CancelledError, Exception):
                    await task
        async with self._control_lock:
            errors: list[str] = []
            if self.transport.connected:
                errors = await self.engine.stop_all()
                try:
                    await self.transport.disconnect()
                except Exception as exc:  # noqa: BLE001
                    errors.append(str(exc))
            self.transport.connected = False
            self.engine.mark_disconnected()
            self._clear_audio_locked()
            self._clear_desktop_locked()
            if errors:
                log.error("关闭时归零失败: %s。请立即用机身按键关机！", "; ".join(errors))
            else:
                log.info("服务关闭：已发送归零指令")
            clients = list(self.clients)
            bridge = self._bridge_ws
        for client in clients:
            with contextlib.suppress(Exception):
                await client.ws.close(code=1001, message=b"server shutdown")
        if bridge is not None:
            with contextlib.suppress(Exception):
                await bridge.close(code=1001, message=b"server shutdown")
        pending = [task for task in self._cleanup_tasks if not task.done()]
        if pending:
            with contextlib.suppress(Exception):
                await asyncio.wait_for(asyncio.gather(*pending, return_exceptions=True), timeout=2.5)

    # ================================================================ 认证 / 工具
    def _prune_invites(self) -> None:
        now = time.time()
        for token in [t for t, inv in self.invites.items() if inv["expires_at"] <= now]:
            self.invites.pop(token, None)

    def _role_for(self, token: str | None) -> tuple[str, str | None] | None:
        if not token:
            return None
        if secrets.compare_digest(token, self.owner_token):
            return "owner", None
        self._prune_invites()
        if token in self.invites:
            return "guest", token
        return None

    def _auth(self, request: web.Request) -> tuple[str, str | None] | None:
        header = request.headers.get("Authorization", "")
        token = header[7:].strip() if header.lower().startswith("bearer ") else request.headers.get("X-Access-Token")
        return self._role_for(token)

    def _need(self, request: web.Request, roles: tuple[str, ...] = ("owner", "guest")) -> tuple[str, str | None]:
        info = self._auth(request)
        if info is None:
            raise ApiError(401, "未授权：缺少或无效的访问令牌", "unauthorized")
        if info[0] not in roles:
            raise ApiError(403, "仅主人可执行此操作", "forbidden")
        return info

    def _audio_view_locked(self) -> dict[str, Any]:
        if not self.audio_owner:
            return {"active": False, "client_id": None, "by": None, "remaining": 0.0}
        return {
            "active": True,
            "client_id": self.audio_owner,
            "by": self.audio_by,
            "remaining": round(max(0.0, self.audio_deadline - time.monotonic()), 2),
        }

    def public_state(self) -> dict[str, Any]:
        connected = bool(self.transport.connected)
        return {
            "levels": self.engine.snapshot(),
            "caps": self.settings.caps(),
            "audio_caps": self.settings.audio_caps(),
            "device": {
                "mode": self.settings.mode,
                "connected": connected,
                "simulated": self.settings.mode == "simulate",
                "bridged": self.settings.mode == "web",
                "name": self.transport.device_name if connected else None,
                "address": self.transport.address if connected else None,
                "warning": self.device_warning,
            },
            "audio": self._audio_view_locked(),
            "clients": len(self.clients),
        }

    async def _send_ws(self, ws: web.WebSocketResponse, message: dict[str, Any], timeout: float = 2.0) -> bool:
        try:
            await asyncio.wait_for(ws.send_json(message), timeout=timeout)
            return True
        except Exception:  # noqa: BLE001
            return False

    async def _send_to(self, client: Client, message: dict[str, Any]) -> bool:
        return await self._send_ws(client.ws, message)

    async def _send_error(self, client: Client, code: str, message: str) -> None:
        await self._send_to(client, {"type": "error", "code": code, "message": message})

    async def _broadcast_locked(self) -> None:
        """向所有页面客户端广播当前状态。调用方必须持有 _control_lock。"""
        message = {"type": "state", "state": self.public_state()}
        async with self._broadcast_lock:
            for client in list(self.clients):
                if not await self._send_to(client, message):
                    # 发送失败的连接交给它的读循环收尾；这里主动触发关闭，避免声控主持者僵死
                    with contextlib.suppress(Exception):
                        await client.ws.close(code=1011, message=b"slow client")

    def track(self, key: str, name: str) -> None:
        """DesktopStudio records completed sessions locally."""

    def _clear_audio_locked(self) -> None:
        self.audio_owner = None
        self.audio_by = None
        self.audio_deadline = 0.0

    def _clear_desktop_locked(self) -> None:
        self.desktop_mode = None
        self.desktop_deadline = 0.0

    def _transport_changed(self, message: str | None) -> None:
        """传输层意外断开的同步回调：转成异步任务处理。"""
        try:
            loop = asyncio.get_running_loop()
        except RuntimeError:
            return
        loop.create_task(self._handle_transport_lost(message))

    async def _handle_transport_lost(self, message: str | None) -> None:
        async with self._control_lock:
            if self.transport.connected:
                return
            self.engine.mark_disconnected()
            self._clear_audio_locked()
            self._clear_desktop_locked()
            reason = message or "蓝牙链路断开"
            self.device_warning = f"{reason}。设备可能仍在运行，请立即用机身按键关机检查，然后重新连接。"
            await self._broadcast_locked()

    async def _fault_locked(self, message: str) -> None:
        """写入失败：归零无法保证送达，断开连接并把警告广播出去。"""
        self._clear_audio_locked()
        self._clear_desktop_locked()
        self.engine.mark_disconnected()
        self.device_warning = (
            f"控制写入失败：{message}。设备可能仍在运行，请立即用机身按键关机，然后重新连接。"
        )
        with contextlib.suppress(Exception):
            await self.transport.disconnect()
        self.transport.connected = False
        await self._broadcast_locked()

    async def _after_connected_locked(self) -> None:
        """新连接建立后先强制归零三路，再解除警告。调用方持有 _control_lock。"""
        self.device_warning = None
        try:
            await self.engine.reset_after_connect()
        except Exception as exc:  # noqa: BLE001
            self.engine.mark_disconnected()
            self._clear_audio_locked()
            self.transport.connected = False
            self.device_warning = f"连接后归零失败：{exc}。设备状态未知，请立即用机身按键关机检查。"
            with contextlib.suppress(Exception):
                await self.transport.disconnect()
            await self._broadcast_locked()
            raise ApiError(502, self.device_warning, "init_failed") from exc
        await self._broadcast_locked()

    async def _stop_all_locked(self, reason: str = "stop") -> list[str]:
        self._clear_audio_locked()
        self._clear_desktop_locked()
        errors: list[str] = []
        if self.transport.connected:
            errors = await self.engine.stop_all()
            if errors:
                self.device_warning = (
                    "停止指令发送失败："
                    + "; ".join(errors)
                    + "。设备可能仍在运行，请立即用机身按键关机，然后重新连接。"
                )
                with contextlib.suppress(Exception):
                    await self.transport.disconnect()
                self.transport.connected = False
                self.engine.mark_disconnected()
        else:
            self.engine.mark_disconnected()
        log.info("全部停止（%s），写入错误=%s", reason, errors)
        await self._broadcast_locked()
        return errors

    # ================================================================ 后台任务
    async def _watchdog_loop(self) -> None:
        interval = max(0.02, float(self.settings.audio_watchdog_interval))
        try:
            while True:
                await asyncio.sleep(interval)
                now_mono = time.monotonic()
                if now_mono - self._last_guest_sweep >= 0.5:
                    self._last_guest_sweep = now_mono
                    # 邀请过期 / 被撤销后，即使访客一直不说话也要把连接关掉
                    self._prune_invites()
                    expired = [
                        c for c in list(self.clients)
                        if c.role == "guest" and c.guest_token not in self.invites
                    ]
                    for c in expired:
                        asyncio.create_task(c.ws.close(code=4401, message=b"invite expired"))
                if self.desktop_mode and now_mono > self.desktop_deadline:
                    async with self._control_lock:
                        if self.desktop_mode and time.monotonic() > self.desktop_deadline:
                            expired_mode = self.desktop_mode
                            self._clear_desktop_locked()
                            errors: list[str] = []
                            if self.transport.connected:
                                errors = await self.engine.stop_all()
                            else:
                                self.engine.mark_disconnected()
                            if errors:
                                self.device_warning = (
                                    "桌面模式超时归零失败：" + "; ".join(errors)
                                    + "。设备可能仍在运行，请立即用机身按键关机。"
                                )
                                self.engine.mark_disconnected()
                                with contextlib.suppress(Exception):
                                    await self.transport.disconnect()
                                self.transport.connected = False
                            log.warning("桌面模式租约超时（%s），已停止并归零；写入错误=%s", expired_mode, errors)
                            await self._broadcast_locked()
                if not self.audio_owner:
                    continue
                async with self._control_lock:
                    if not self.audio_owner or time.monotonic() <= self.audio_deadline:
                        continue
                    expired_by = self.audio_by
                    self._clear_audio_locked()
                    errors: list[str] = []
                    if self.transport.connected:
                        errors = await self.engine.stop_all()
                    else:
                        self.engine.mark_disconnected()
                    if errors:
                        self.device_warning = (
                            "声控超时归零失败："
                            + "; ".join(errors)
                            + "。设备可能仍在运行，请立即用机身按键关机。"
                        )
                        self.engine.mark_disconnected()
                        with contextlib.suppress(Exception):
                            await self.transport.disconnect()
                        self.transport.connected = False
                    log.warning("声控租约超时（%s），已停止并归零；写入错误=%s", expired_by, errors)
                    await self._broadcast_locked()
        except asyncio.CancelledError:
            raise

    async def _keepalive_loop(self) -> None:
        interval = max(0.05, float(self.settings.keepalive_interval))
        try:
            while True:
                await asyncio.sleep(interval)
                if not self.transport.connected or not self.transport.needs_keepalive:
                    continue
                async with self._control_lock:
                    if not self.transport.connected or not self.transport.needs_keepalive:
                        continue
                    try:
                        await self.engine.keepalive()
                    except Exception as exc:  # noqa: BLE001
                        log.warning("保活写入失败: %s", exc)
                        self._clear_audio_locked()
                        self.engine.mark_disconnected()
                        self.transport.connected = False
                        self.device_warning = (
                            f"保活写入失败：{exc}。设备可能仍在运行，请立即用机身按键关机检查，然后重新连接。"
                        )
                        with contextlib.suppress(Exception):
                            await self.transport.disconnect()
                        await self._broadcast_locked()
        except asyncio.CancelledError:
            raise

    # ================================================================ 静态页面
    async def _index(self, _request: web.Request) -> web.FileResponse:
        return web.FileResponse(STATIC_DIR / "index.html", headers={"Cache-Control": "no-store"})

    async def _bridge_page(self, _request: web.Request) -> web.FileResponse:
        return web.FileResponse(STATIC_DIR / "bridge.html", headers={"Cache-Control": "no-store"})

    async def _desktop_page(self, _request: web.Request) -> web.FileResponse:
        return web.FileResponse(DESKTOP_DIR / "index.html", headers={"Cache-Control": "no-store"})

    async def _favicon(self, _request: web.Request) -> web.Response:
        return web.Response(status=204)

    # ================================================================ HTTP API
    async def _api_desktop_start(self, request: web.Request) -> web.Response:
        self._need(request, ("owner",))
        body = await _read_json(request, optional=True)
        mode = str(body.get("mode") or "desktop")[:32]
        if mode == "heart":
            raise ApiError(400, "请通过心动模式专用入口启动")
        async with self._control_lock:
            if self.desktop_mode == "heart":
                raise ApiError(409, "请先停止心动模式")
            if not self.transport.connected:
                raise ApiError(409, "蓝牙尚未连接，请先到「声控台」连接啵啵贝（或使用模拟模式）", "device_offline")
            self._clear_audio_locked()
            self._clear_desktop_locked()
            errors = await self.engine.stop_all()
            if errors:
                self.device_warning = "启动前归零失败：" + "; ".join(errors) + "。设备可能仍在运行，请立即用机身按键关机。"
                self.engine.mark_disconnected()
                await self._broadcast_locked()
                raise ApiError(502, self.device_warning, "init_failed")
            self.desktop_mode = mode
            self.track("mode", getattr(self, "names", {}).get(mode, "桌面控制"))
            self.desktop_deadline = time.monotonic() + 3.0
            await self._broadcast_locked()
            return _ok(mode=mode, state=self.public_state())

    async def _api_desktop_output(self, request: web.Request) -> web.Response:
        self._need(request, ("owner",))
        body = await _read_json(request, optional=True)
        try:
            raw = {m: clamp_level(body.get(m, 0), 100) for m in MOTORS}
        except ValueError as exc:
            raise ApiError(400, str(exc), "bad_request") from exc
        async with self._control_lock:
            if not self.desktop_mode or self.desktop_mode == "heart":
                raise ApiError(409, "桌面模式未启动", "not_started")
            if not self.transport.connected:
                self._clear_desktop_locked()
                await self._broadcast_locked()
                raise ApiError(409, "设备已断开，桌面模式已停止", "device_offline")
            self.desktop_deadline = time.monotonic() + 3.0
            try:
                changed = await self.engine.set_levels(raw)
            except TransportError as exc:
                self._clear_desktop_locked()
                await self._fault_locked(str(exc))
                raise ApiError(502, f"控制写入失败：{exc}", "write_failed") from exc
            except ValueError as exc:
                raise ApiError(400, str(exc), "bad_request") from exc
            if changed:
                await self._broadcast_locked()
            return _ok(levels=self.engine.snapshot(), mode=self.desktop_mode)

    async def _api_desktop_stop(self, request: web.Request) -> web.Response:
        self._need(request, ("owner",))
        async with self._control_lock:
            self._clear_desktop_locked()
            errors = await self.engine.stop_all() if self.transport.connected else []
            if not self.transport.connected:
                self.engine.mark_disconnected()
            await self._broadcast_locked()
            return _ok(levels=self.engine.snapshot(), errors=errors)

    async def _api_desktop_game_config_get(self, request: web.Request) -> web.Response:
        self._need(request, ("owner",))
        game = request.query.get("game", "")
        if not game:
            return _ok(configs=self.game_configs.all())
        if game not in GAMES:
            raise ApiError(404, f"未知小游戏：{game}", "not_found")
        return _ok(game=game, config=self.game_configs.get(game))

    async def _api_desktop_game_config_set(self, request: web.Request) -> web.Response:
        self._need(request, ("owner",))
        body = await _read_json(request, optional=True)
        game = str(body.get("game") or "")
        if game not in GAMES:
            raise ApiError(400, f"未知小游戏：{game}", "bad_request")
        reset = bool(body.get("reset"))
        raw = body.get("config")
        if raw is not None and not isinstance(raw, dict):
            raise ApiError(400, "config 必须是对象", "bad_request")
        try:
            cfg = self.game_configs.update(game, raw or {}, reset=reset)
        except ValueError as exc:
            raise ApiError(400, str(exc), "bad_request") from exc
        return _ok(game=game, config=cfg, configs=self.game_configs.all())

    async def _api_desktop_update_check(self, request: web.Request) -> web.Response:
        self._need(request, ("owner",))
        try:
            result = await self.desktop_updater.check()
        except Exception as exc:  # noqa: BLE001
            raise ApiError(502, f"检查更新失败：{exc}", "update_check_failed") from exc
        return _ok(**result)

    async def _api_desktop_update_download(self, request: web.Request) -> web.Response:
        self._need(request, ("owner",))
        try:
            status = await self.desktop_updater.start_download()
        except RuntimeError as exc:
            raise ApiError(409, str(exc), "update_download_failed") from exc
        return _ok(status=status)

    async def _api_desktop_update_status(self, request: web.Request) -> web.Response:
        self._need(request, ("owner",))
        return _ok(status=self.desktop_updater.get_status())

    async def _api_desktop_update_apply(self, request: web.Request) -> web.Response:
        self._need(request, ("owner",))
        try:
            message = self.desktop_updater.apply()
        except RuntimeError as exc:
            raise ApiError(409, str(exc), "update_apply_failed") from exc
        # 替换前先安全归零，并广播给可能的控制端
        async with self._control_lock:
            self._clear_audio_locked()
            self._clear_desktop_locked()
            if self.transport.connected:
                with contextlib.suppress(Exception):
                    await self.engine.stop_all()
            await self._broadcast_locked()
        callback = self.desktop_exit_callback
        if callback is not None:
            # 先让 HTTP 响应回到页面，再退出进程，由更新助手等待退出后替换 EXE 并重启
            # 给批处理更新助手足够时间启动（cmd.exe 启动很快）；助手会等待本进程退出后再覆盖 EXE
            asyncio.get_running_loop().call_later(2.0, callback)
        return _ok(message=message)

    async def _api_state(self, request: web.Request) -> web.Response:
        role, _guest = self._need(request)
        return _ok(role=role, state=self.public_state(), client_count=len(self.clients))

    async def _api_scan(self, request: web.Request) -> web.Response:
        self._need(request, ("owner",))
        if self.settings.mode != "ble":
            raise ApiError(400, "仅 ble 模式需要扫描本机蓝牙；web 模式请在桥接页选择设备", "wrong_mode")
        if self._scan_lock.locked():
            raise ApiError(409, "正在扫描中，请稍候", "busy")
        async with self._scan_lock:
            try:
                devices = await self.transport.scan(timeout=6.0)
            except Exception as exc:  # noqa: BLE001
                raise ApiError(502, f"蓝牙扫描失败：{exc}。请确认电脑蓝牙已打开并已授予权限", "scan_failed") from exc
        return _ok(devices=devices)

    async def _api_connect(self, request: web.Request) -> web.Response:
        self._need(request, ("owner",))
        body = await _read_json(request, optional=True)
        target = body.get("address")
        if target is not None and (not isinstance(target, str) or not target.strip()):
            raise ApiError(400, "address 必须是非空字符串", "bad_request")
        target = target.strip() if isinstance(target, str) else None
        async with self._control_lock:
            if self.settings.mode == "web":
                raise ApiError(400, "web 模式请在蓝牙桥接页面连接设备", "wrong_mode")
            if self.transport.connected:
                return _ok(state=self.public_state())
            try:
                await self.transport.connect(target)
            except Exception as exc:  # noqa: BLE001
                if self.transport.connected:
                    with contextlib.suppress(Exception):
                        await self.transport.disconnect()
                self.transport.connected = False
                self.engine.mark_disconnected()
                raise ApiError(502, f"连接失败：{exc}", "connect_failed") from exc
            await self._after_connected_locked()
            return _ok(state=self.public_state())

    async def _api_disconnect(self, request: web.Request) -> web.Response:
        self._need(request, ("owner",))
        async with self._control_lock:
            errors: list[str] = []
            if self.transport.connected:
                errors = await self.engine.stop_all()
                with contextlib.suppress(Exception):
                    await self.transport.disconnect()
                self.transport.connected = False
            self.engine.mark_disconnected()
            self._clear_audio_locked()
            self._clear_desktop_locked()
            if errors:
                self.device_warning = (
                    "断开前归零失败：" + "; ".join(errors) + "。设备可能仍在运行，请立即用机身按键关机检查。"
                )
            else:
                self.device_warning = None
            await self._broadcast_locked()
            return _ok(state=self.public_state())

    async def _api_stop(self, request: web.Request) -> web.Response:
        self._need(request)
        async with self._control_lock:
            errors = await self._stop_all_locked("http_stop")
            return _ok(state=self.public_state(), errors=errors)

    async def _api_invite(self, request: web.Request) -> web.Response:
        self._need(request, ("owner",))
        body = await _read_json(request, optional=True)
        ttl_raw = body.get("ttl_minutes", self.settings.invite_ttl_minutes)
        if isinstance(ttl_raw, bool) or not isinstance(ttl_raw, (int, float)) or not (1 <= float(ttl_raw) <= MAX_INVITE_MINUTES):
            raise ApiError(400, f"ttl_minutes 必须在 1..{MAX_INVITE_MINUTES} 分钟之间", "bad_request")
        ttl_minutes = int(ttl_raw)
        self._prune_invites()
        if len(self.invites) >= MAX_INVITES:
            raise ApiError(429, "有效邀请数量已达上限，请先撤销旧邀请", "too_many_invites")
        token = secrets.token_urlsafe(12)
        now = time.time()
        self.invites[token] = {"token": token, "created_at": now, "expires_at": now + ttl_minutes * 60, "label": "访客"}
        log.info("已生成访客邀请，有效期 %s 分钟", ttl_minutes)
        return _ok(token=token, expires_at=self.invites[token]["expires_at"], ttl_minutes=ttl_minutes)

    async def _api_invites(self, request: web.Request) -> web.Response:
        self._need(request, ("owner",))
        self._prune_invites()
        items = [
            {"token": inv["token"], "created_at": inv["created_at"], "expires_at": inv["expires_at"], "label": inv.get("label", "访客")}
            for inv in sorted(self.invites.values(), key=lambda i: i["created_at"], reverse=True)
        ]
        return _ok(invites=items)

    async def _api_invite_revoke(self, request: web.Request) -> web.Response:
        self._need(request, ("owner",))
        body = await _read_json(request)
        token = body.get("token")
        if not isinstance(token, str) or not token:
            raise ApiError(400, "缺少 token", "bad_request")
        existed = self.invites.pop(token, None) is not None
        victims = [c for c in self.clients if c.guest_token == token]
        for client in victims:
            with contextlib.suppress(Exception):
                await client.ws.close(code=4401, message=b"invite revoked")
        return _ok(revoked=existed, disconnected=len(victims))

    # ================================================================ WebSocket
    async def _ws(self, request: web.Request) -> web.StreamResponse:
        info = self._role_for(request.query.get("token"))
        if info is None:
            raise web.HTTPUnauthorized(text="invalid or expired token")
        role, guest_token = info

        if request.query.get("bridge") == "1":
            if role != "owner":
                raise web.HTTPForbidden(text="only the owner can open a Bluetooth bridge")
            if self.settings.mode != "web":
                raise web.HTTPBadRequest(text="bridge is only available in web mode")
            return await self._ws_bridge(request)

        ws = web.WebSocketResponse(heartbeat=30, max_msg_size=MAX_WS_MSG)
        await ws.prepare(request)
        fallback = "主人" if role == "owner" else "访客"
        client = Client(
            ws=ws,
            client_id=secrets.token_hex(4),
            role=role,
            name=_clean_name(request.query.get("name"), fallback),
            guest_token=guest_token,
            last_pong=time.monotonic(),
        )
        async with self._control_lock:
            self.clients.add(client)
            hello = {
                "type": "hello",
                "client_id": client.client_id,
                "role": client.role,
                "name": client.name,
                "state": self.public_state(),
            }
        await self._send_to(client, hello)
        log.info("客户端接入: %s(%s) role=%s，当前 %s 个控制端", client.name, client.client_id, client.role, len(self.clients))
        async with self._control_lock:
            await self._broadcast_locked()

        try:
            async for msg in ws:
                if msg.type == WSMsgType.TEXT:
                    try:
                        data = json.loads(msg.data)
                    except (ValueError, TypeError):
                        continue
                    if isinstance(data, dict):
                        await self._handle_ws_message(client, data)
                elif msg.type == WSMsgType.ERROR:
                    break
        finally:
            # 独立任务执行收尾：即使请求任务在断开瞬间被取消，三路归零也必须完整跑完
            self._spawn_cleanup(client)
        return ws

    def _spawn_cleanup(self, client: Client) -> None:
        task = asyncio.create_task(self._remove_client(client), name="bobobei-cleanup-client")
        self._cleanup_tasks.add(task)
        task.add_done_callback(self._cleanup_tasks.discard)

    async def _handle_ws_message(self, client: Client, data: dict[str, Any]) -> None:
        if client.role == "guest":
            self._prune_invites()
            if client.guest_token not in self.invites:
                await self._send_error(client, "token_expired", "访客邀请已过期或被撤销")
                with contextlib.suppress(Exception):
                    await client.ws.close(code=4401, message=b"invite expired")
                return
        mtype = data.get("type")
        try:
            if mtype == "set":
                await self._handle_set(client, data)
            elif mtype == "stop":
                async with self._control_lock:
                    await self._stop_all_locked("client_stop")
            elif mtype == "audio_start":
                await self._handle_audio_start(client)
            elif mtype == "audio_frame":
                await self._handle_audio_frame(client, data.get("levels"))
            elif mtype == "audio_stop":
                async with self._control_lock:
                    await self._stop_all_locked("audio_stop")
            elif mtype == "ping":
                await self._send_to(client, {"type": "pong"})
            elif mtype == "set_name":
                new_name = _clean_name(data.get("name"), client.name)
                async with self._control_lock:
                    client.name = new_name
                    if self.audio_owner == client.client_id:
                        self.audio_by = new_name
                    await self._broadcast_locked()
        except Exception as exc:  # noqa: BLE001 - 单条消息失败不应打断整个 WS
            log.exception("处理 WS 消息失败: %s", mtype)
            await self._send_error(client, "server_error", f"服务器处理失败：{exc}")

    async def _handle_set(self, client: Client, data: dict[str, Any]) -> None:
        motor = data.get("motor")
        if motor not in MOTORS:
            await self._send_error(client, "bad_request", "未知马达")
            return
        try:
            level = clamp_level(data.get("level"), 100)
        except ValueError as exc:
            await self._send_error(client, "bad_request", str(exc))
            return

        async with self._control_lock:
            if self.desktop_mode == "heart":
                await self._send_error(client, "busy", "请先停止心动模式")
                return
            if not self.transport.connected:
                await self._send_error(client, "device_offline", "设备未连接，请先连接蓝牙玩具")
                return
            if self.audio_owner is not None:
                if self.audio_owner != client.client_id and client.role != "owner":
                    await self._send_error(
                        client,
                        "audio_busy",
                        f"正在由 {self.audio_by or '对方'} 进行声控；请先停止声控再手动调节",
                    )
                    return
                # 主人或声控主持者改用滑杆：手动接管，结束声控租约（不额外归零，随后覆盖该通道）
                log.info("手动接管声控：%s", client.name)
                self._clear_audio_locked()
                self._clear_desktop_locked()
            try:
                await self.engine.set_level(motor, level)
            except ValueError as exc:
                await self._send_error(client, "bad_request", str(exc))
                return
            except TransportError as exc:
                await self._send_error(client, "write_failed", f"控制写入失败：{exc}")
                await self._fault_locked(str(exc))
                return
            await self._broadcast_locked()

    async def _handle_audio_start(self, client: Client) -> None:
        async with self._control_lock:
            if self.desktop_mode == "heart":
                await self._send_error(client, "busy", "请先停止心动模式")
                return
            if not self.transport.connected:
                await self._send_error(client, "device_offline", "设备未连接，无法开启声控")
                return
            if self.audio_owner is not None and self.audio_owner != client.client_id:
                await self._send_error(client, "audio_busy", f"正在由 {self.audio_by or '对方'} 进行声控，请先停止")
                return
            # 开启声控前先归零，避免继承上一位控制者留下的强度
            self._clear_desktop_locked()
            errors = await self.engine.stop_all()
            if errors:
                message = "归零失败：" + "; ".join(errors) + "。设备可能仍在运行，请立即用机身按键关机。"
                self.device_warning = message
                self._clear_audio_locked()
                self.engine.mark_disconnected()
                with contextlib.suppress(Exception):
                    await self.transport.disconnect()
                self.transport.connected = False
                await self._send_error(client, "write_failed", message)
                await self._broadcast_locked()
                return
            self.track("audio", "声控")
            self.audio_owner = client.client_id
            self.audio_by = client.name
            self.audio_deadline = time.monotonic() + float(self.settings.audio_lease_ttl)
            await self._send_to(client, {"type": "ack", "for": "audio_start"})
            log.info("声控会话开始：%s(%s)", client.name, client.client_id)
            await self._broadcast_locked()

    async def _handle_audio_frame(self, client: Client, levels: Any) -> None:
        async with self._control_lock:
            if self.audio_owner != client.client_id:
                now = time.monotonic()
                if now - client.last_reject_at > 1.0:
                    client.last_reject_at = now
                    await self._send_error(client, "audio_not_active", "声控会话已结束")
                return
            if not self.transport.connected:
                self._clear_audio_locked()
                await self._send_error(client, "device_offline", "设备已断开，声控已停止")
                await self._broadcast_locked()
                return
            if not isinstance(levels, dict):
                return
            audio_caps = self.settings.audio_caps()
            clean: dict[str, int] = {}
            try:
                for motor in MOTORS:
                    if motor in levels:
                        clean[motor] = clamp_level(levels[motor], audio_caps[motor])
            except ValueError:
                return
            if not clean:
                return
            self.audio_deadline = time.monotonic() + float(self.settings.audio_lease_ttl)
            try:
                changed = await self.engine.set_levels(clean, caps=audio_caps)
            except TransportError as exc:
                await self._send_error(client, "write_failed", f"控制写入失败：{exc}")
                await self._fault_locked(str(exc))
                return
            except ValueError:
                return
            if changed:
                await self._broadcast_locked()

    async def _remove_client(self, client: Client) -> None:
        async with self._control_lock:
            self.clients.discard(client)
            if self.audio_owner == client.client_id:
                log.warning("声控主持者 %s 连接断开，停止并归零", client.name)
                self._clear_audio_locked()
                errors: list[str] = []
                if self.transport.connected:
                    errors = await self.engine.stop_all()
                else:
                    self.engine.mark_disconnected()
                if errors:
                    self.device_warning = (
                        "声控主持者掉线后归零失败：" + "; ".join(errors) + "。设备可能仍在运行，请立即用机身按键关机。"
                    )
                    self.engine.mark_disconnected()
                    with contextlib.suppress(Exception):
                        await self.transport.disconnect()
                    self.transport.connected = False
                await self._broadcast_locked()
            else:
                await self._broadcast_locked()
        log.info("客户端离开: %s(%s)，剩余 %s 个控制端", client.name, client.client_id, len(self.clients))

    # ================================================================ 蓝牙桥（web 模式）
    async def _ws_bridge(self, request: web.Request) -> web.StreamResponse:
        old = self._bridge_ws
        ws = web.WebSocketResponse(heartbeat=30, max_msg_size=MAX_WS_MSG)
        await ws.prepare(request)
        if old is not None and old is not ws:
            with contextlib.suppress(Exception):
                await old.close(code=4002, message=b"replaced by a newer bridge")

        stale = False
        async with self._control_lock:
            stale = self.transport.connected or self.audio_owner is not None or self._bridge_ws is not None
            self._bridge_ws = ws
            self.transport.send_json = ws.send_json
            if stale:
                self.transport.connected = False
                self.engine.mark_disconnected()
                self._clear_audio_locked()
                self._clear_desktop_locked()
                self.device_warning = "蓝牙桥页面已重新连接或更换，设备状态未知；请重新连接玩具，并确认设备没有继续运行。"
            await self._broadcast_locked()
        await self._send_ws(ws, {"type": "bridge_hello"})
        log.info("蓝牙桥已连接（web 模式）")

        try:
            async for msg in ws:
                if msg.type != WSMsgType.TEXT:
                    if msg.type == WSMsgType.ERROR:
                        break
                    continue
                try:
                    data = json.loads(msg.data)
                except (ValueError, TypeError):
                    continue
                if not isinstance(data, dict):
                    continue
                mtype = data.get("type")
                if mtype == "bridge_status":
                    connected = bool(data.get("connected"))
                    name = _clean_name(data.get("name"), "SOSEXY")
                    error = data.get("error")
                    async with self._control_lock:
                        if self._bridge_ws is not ws:
                            continue
                        was = self.transport.connected
                        if connected and not was:
                            self.transport.connected = True
                            self.transport.device_name = name
                            self.transport.address = data.get("address") if isinstance(data.get("address"), str) else None
                            try:
                                await self._after_connected_locked()
                            except ApiError:
                                pass
                        elif was and not connected:
                            self.transport.connected = False
                            self.engine.mark_disconnected()
                            self._clear_audio_locked()
                            graceful = bool(data.get("graceful")) and not (isinstance(error, str) and error)
                            if graceful:
                                self.device_warning = None
                            else:
                                reason = error if isinstance(error, str) and error else "蓝牙连接已断开"
                                self.device_warning = f"{reason}。设备可能仍在运行，请立即用机身按键关机检查。"
                            await self._broadcast_locked()
                        elif was and connected:
                            if isinstance(data.get("name"), str):
                                self.transport.device_name = name
                            if isinstance(data.get("error"), str) and data["error"]:
                                log.warning("蓝牙桥提示: %s", data["error"])
                            await self._broadcast_locked()
                        else:
                            # 未连接且连接失败：不把普通连接失败当成「设备正在运行」的警告
                            if isinstance(error, str) and error:
                                log.info("蓝牙桥连接失败：%s", error)
                elif mtype == "bridge_log":
                    log.debug("bridge: %s", data.get("message"))
                elif mtype == "bridge_ack":
                    pass
        finally:
            async with self._control_lock:
                if self._bridge_ws is ws:
                    self._bridge_ws = None
                    self.transport.send_json = None
                    if self.transport.connected:
                        self.transport.connected = False
                        self.engine.mark_disconnected()
                        self._clear_audio_locked()
                        self._clear_desktop_locked()
                        self.device_warning = "蓝牙桥已离线。设备可能仍在运行，请立即检查并物理关机。"
                        await self._broadcast_locked()
                    log.info("蓝牙桥已断开")
        return ws


def create_app(settings: Settings) -> web.Application:
    return Studio(settings).app


STUDIO_KEY = web.AppKey("studio", Studio)
