#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""啵啵贝控制台 · Windows 桌面版启动器。

在同一个本机 Python 后端之上提供原生窗口（WebView2 / pywebview）：
  声控台（原有 PC 网页端完整保留）
  寸止模式（Edgeing）
  传统模式（40 个手册预设）
  小游戏（打地鼠 / 贪吃蛇 / 消消乐 / 扑翅 / 跳一跳）

默认以 ble 模式启动；可用 --mode simulate 做无硬件演示。
"""
from __future__ import annotations

import argparse
import asyncio
import logging
import os
import secrets
import socket
import sys
import threading
import time
from pathlib import Path

from aiohttp import web

from bobobei.config import Settings
from bobobei.server import STUDIO_KEY
from bobobei.desktop_session import DesktopStudio

APP_NAME = "啵啵贝控制台 · 桌面版"
APP_VERSION = "1.3.0"


def setup_logging() -> Path | None:
    """windowed exe 没有控制台：日志写到 %LOCALAPPDATA%\\BoboBeiDesktop\\desktop.log。"""
    try:
        base = os.environ.get("LOCALAPPDATA") or str(Path.home())
        log_dir = Path(base) / "BoboBeiDesktop"
        log_dir.mkdir(parents=True, exist_ok=True)
        log_file = log_dir / "desktop.log"
        handlers: list[logging.Handler] = [logging.FileHandler(log_file, encoding="utf-8")]
        if not getattr(sys, "frozen", False):
            handlers.append(logging.StreamHandler(sys.stdout))
        logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)-7s %(name)s: %(message)s", handlers=handlers)
        return log_file
    except Exception:
        logging.basicConfig(level=logging.INFO)
        return None


def pick_port(preferred: int) -> int:
    for port in range(preferred, preferred + 30):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
            try:
                s.bind(("127.0.0.1", port))
                return port
            except OSError:
                continue
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class ServerThread(threading.Thread):
    def __init__(self, settings: Settings, holder: dict):
        super().__init__(name="bobobei-desktop-server", daemon=True)
        self.settings = settings
        self.holder = holder

    def run(self) -> None:
        loop = asyncio.new_event_loop()
        asyncio.set_event_loop(loop)
        self.holder["loop"] = loop
        try:
            app = DesktopStudio(self.settings).app
            self.holder["app"] = app
            self.holder["studio"] = app[STUDIO_KEY]
            # 自更新助手替换完成前，由更新接口安排进程退出
            app[STUDIO_KEY].desktop_exit_callback = lambda: os._exit(0)

            async def main() -> None:
                runner = web.AppRunner(app, access_log=None)
                await runner.setup()
                site = web.TCPSite(runner, "127.0.0.1", self.settings.port)
                await site.start()
                self.holder["ready"].set()
                try:
                    await asyncio.Event().wait()
                finally:
                    await runner.cleanup()

            loop.run_until_complete(main())
        except Exception as exc:  # noqa: BLE001
            logging.getLogger("desktop").exception("桌面服务异常: %s", exc)
            self.holder["ready"].set()


def wait_ready(port: int, timeout: float = 8.0) -> bool:
    end = time.time() + timeout
    while time.time() < end:
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=0.3):
                return True
        except OSError:
            time.sleep(0.08)
    return False


def shutdown_output(holder: dict) -> None:
    loop = holder.get("loop")
    studio = holder.get("studio")
    if loop is None or studio is None:
        return
    try:
        async def do_stop() -> None:
            async with studio._control_lock:
                studio._clear_desktop_locked()
                studio._clear_audio_locked()
                studio.finish("link", "窗口关闭")
                studio.flush_records()
                if studio.transport.connected:
                    try:
                        await studio.engine.stop_all()
                    except Exception:
                        logging.getLogger("desktop").exception("退出归零失败")
        fut = asyncio.run_coroutine_threadsafe(do_stop(), loop)
        fut.result(timeout=2.5)
    except Exception:
        pass


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    p = argparse.ArgumentParser(description=f"{APP_NAME} {APP_VERSION}")
    p.add_argument("--mode", choices=("ble", "simulate", "web"), default=os.environ.get("BOBOBEI_MODE", "ble"), help="设备模式：ble=Windows 蓝牙直连（默认）；simulate=模拟设备；web=蓝牙桥接页")
    p.add_argument("--port", type=int, default=int(os.environ.get("BOBOBEI_PORT", "8799")), help="本机服务端口（默认 8799；占用时自动向后寻找）")
    p.add_argument("--token", default="", help="指定主人令牌（默认随机生成）")
    p.add_argument("--headless", action="store_true", help="不打开窗口，仅启动本机服务（调试/自动测试用）")
    p.add_argument("--max-electric", type=int, default=30, help="手动/桌面输出电击上限 0-100（默认 30）")
    p.add_argument("--audio-max-electric", type=int, default=15, help="声控电击上限 0-100（默认 15）")
    p.add_argument("--debug", action="store_true", help="开启 WebView 调试")
    return p.parse_args(argv)


def main(argv: list[str] | None = None) -> None:
    args = parse_args(argv)
    log_file = setup_logging()
    log = logging.getLogger("desktop")
    os.environ["BOBOBEI_DESKTOP_VERSION"] = APP_VERSION
    if not (1 <= args.port <= 65535):
        raise SystemExit("port 必须在 1..65535")
    port = args.port if args.headless else pick_port(args.port)
    token = args.token or secrets.token_urlsafe(16)
    settings = Settings(
        host="127.0.0.1", port=port, mode=args.mode, owner_token=token,
        max_electric=args.max_electric, audio_max_electric=args.audio_max_electric,
        open_browser=False, log_level="INFO",
    )
    holder: dict = {"ready": threading.Event()}
    server = ServerThread(settings, holder)
    server.start()
    if not holder["ready"].wait(8.0) or not wait_ready(port, 8.0):
        log.error("本机服务启动失败，日志: %s", log_file)
        raise SystemExit(1)
    url = f"http://127.0.0.1:{port}/desktop?token={token}"
    log.info("%s %s 已启动：%s (mode=%s)", APP_NAME, APP_VERSION, url, args.mode)
    if args.headless:
        print(url, flush=True)
        try:
            while True:
                time.sleep(1)
        except KeyboardInterrupt:
            shutdown_output(holder)
        return

    import webview  # 延迟导入：headless 测试不需要图形库

    window = webview.create_window(
        f"{APP_NAME} v{APP_VERSION}",
        url,
        width=1320,
        height=880,
        min_size=(1040, 680),
        background_color="#111316",
        text_select=True,
    )

    def on_closed() -> None:
        shutdown_output(holder)

    window.events.closed += on_closed
    try:
        webview.start(gui="edgechromium", debug=args.debug, private_mode=False)
    finally:
        shutdown_output(holder)


if __name__ == "__main__":
    main()
