"""命令行入口：python -m bobobei / python run.py"""

from __future__ import annotations

import argparse
import logging
import os
import socket
import sys

from aiohttp import web

from . import __version__
from .config import MODES, Settings
from .server import STUDIO_KEY, create_app

log = logging.getLogger("bobobei")


def _lan_ip() -> str | None:
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            s.connect(("10.255.255.255", 1))
            ip = s.getsockname()[0]
            if ip and not ip.startswith("127."):
                return ip
        finally:
            s.close()
    except OSError:
        pass
    try:
        ip = socket.gethostbyname(socket.gethostname())
        return None if ip.startswith("127.") else ip
    except OSError:
        return None


def build_settings(argv: list[str] | None = None) -> Settings:
    parser = argparse.ArgumentParser(
        prog="bobobei",
        description="啵啵贝 Pro 声控台：本地运行 · 远程控制 · 按声音频率驱动三路马达",
    )
    parser.add_argument("--version", action="version", version=f"%(prog)s {__version__}")
    parser.add_argument("--host", default=os.environ.get("BOBOBEI_HOST", "0.0.0.0"))
    parser.add_argument("--port", type=int, default=int(os.environ.get("BOBOBEI_PORT", "8787")))
    parser.add_argument("--mode", choices=MODES, default=os.environ.get("BOBOBEI_MODE", "ble"),
                        help="ble=电脑蓝牙(默认) / simulate=模拟设备(无需硬件) / web=浏览器 Web Bluetooth 桥")
    parser.add_argument("--token", default=os.environ.get("BOBOBEI_TOKEN", ""),
                        help="主人访问令牌；不传则每次启动随机生成并打印")
    parser.add_argument("--max-suction", type=int, default=100, help="手动/远程吮吸上限 0-100（默认 100）")
    parser.add_argument("--max-vibration", type=int, default=100, help="手动/远程震动上限 0-100（默认 100）")
    parser.add_argument("--max-electric", type=int, default=30, help="手动/远程电流上限 0-100（默认 30，保守值）")
    parser.add_argument("--audio-max-suction", type=int, default=100, help="声控吮吸上限（默认 100）")
    parser.add_argument("--audio-max-vibration", type=int, default=100, help="声控震动上限（默认 100）")
    parser.add_argument("--audio-max-electric", type=int, default=15, help="声控电流上限（默认 15，保守值）")
    parser.add_argument("--keepalive", type=float, default=10.0, help="同值保活重发间隔秒（默认 10；0 关闭）")
    parser.add_argument("--lease-ttl", type=float, default=1.6, help="声控帧租约超时秒（默认 1.6，超时自动归零）")
    parser.add_argument("--invite-ttl", type=int, default=720, help="访客邀请默认有效分钟数（默认 720 = 12 小时）")
    parser.add_argument("--write-response", choices=("auto", "on", "off"), default="auto",
                        help="bleak 写入是否要求 ATT 响应（默认 auto：按特征属性）")
    parser.add_argument("--init-frame", action="store_true", help="连接后额外发送 8 字节握手帧（默认不发送）")
    parser.add_argument("--open-browser", action="store_true", help="启动后自动打开主人页面")
    parser.add_argument("--log-level", choices=("DEBUG", "INFO", "WARNING", "ERROR"), default="INFO")
    ns = parser.parse_args(argv)

    if not (1 <= ns.port <= 65535):
        parser.error("port 必须在 1..65535")
    if ns.lease_ttl < 0.3:
        parser.error("lease-ttl 不能小于 0.3 秒")
    if ns.keepalive < 0:
        parser.error("keepalive 不能为负")

    settings = Settings(
        host=ns.host,
        port=ns.port,
        mode=ns.mode,
        owner_token=ns.token,
        max_suction=ns.max_suction,
        max_vibration=ns.max_vibration,
        max_electric=ns.max_electric,
        audio_max_suction=ns.audio_max_suction,
        audio_max_vibration=ns.audio_max_vibration,
        audio_max_electric=ns.audio_max_electric,
        keepalive_interval=ns.keepalive,
        audio_lease_ttl=ns.lease_ttl,
        invite_ttl_minutes=ns.invite_ttl,
        write_response=ns.write_response,
        init_frame=ns.init_frame,
        open_browser=ns.open_browser,
        log_level=ns.log_level.upper(),
    )
    return settings


def print_banner(settings: Settings, studio_app: web.Application, token: str) -> None:
    port = settings.port
    local = f"http://localhost:{port}/?token={token}"
    lan_ip = _lan_ip()
    print("")
    print("  ┌──────────────────────────────────────────────────────────────┐")
    print("  │              啵啵贝 Pro · 声控台  已启动                     │")
    print("  └──────────────────────────────────────────────────────────────┘")
    print(f"  运行模式 : {settings.mode}" + ("  （模拟设备，不会真的发蓝牙指令）" if settings.mode == "simulate" else ""))
    if settings.mode == "web":
        print(f"  蓝牙桥页 : http://localhost:{port}/bridge.html?token={token}")
    print(f"  本机入口 : {local}")
    if lan_ip:
        print(f"  同一WiFi : http://{lan_ip}:{port}/?token={token}   （手机扫码/输入此地址）")
    print(f"  主人令牌 : {token}")
    print("  远程访问 : 用隧道把本机端口暴露为 HTTPS，例如：")
    print(f"             cloudflared tunnel --url http://localhost:{port}")
    print("             然后把得到的 https 地址发给对方（带 ?token=访客令牌）")
    print("  访客邀请 : 在页面右侧「远程控制」卡片一键生成，可随时撤销")
    print(f"  电流上限 : 手动 {settings.max_electric}% / 声控 {settings.audio_max_electric}%（可用 --max-electric 调整）")
    print("  停止方式 : 页面底部「全部停止」；Ctrl+C 退出时也会尝试归零")
    print("  安全提醒 : 首次使用请取下设备放在桌面验证；微电流请从低强度开始；")
    print("             断链后设备可能仍在运行，需立即用机身按键开机/关机。")
    print("")


def main(argv: list[str] | None = None) -> None:
    settings = build_settings(argv)
    level = getattr(logging, settings.log_level.upper(), logging.INFO)
    logging.basicConfig(
        level=level,
        format="%(asctime)s %(levelname)-7s %(name)s: %(message)s",
        datefmt="%H:%M:%S",
    )
    logging.getLogger("aiohttp.access").setLevel(logging.WARNING)
    # Windows 上浏览器强行关闭标签页时，asyncio Proactor 偶尔会打印 ConnectionResetError 噪音；
    # 这类断开由我们的 WS 读循环正常收尾，不必惊动使用者。
    logging.getLogger("asyncio").setLevel(logging.CRITICAL)

    app = create_app(settings)
    studio = app[STUDIO_KEY]
    print_banner(settings, app, studio.owner_token)
    try:
        web.run_app(
            app,
            host=settings.host,
            port=settings.port,
            print=None,
            access_log=None,
            handle_signals=True,
        )
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
