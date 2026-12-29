"""运行配置。"""

from __future__ import annotations

from dataclasses import dataclass, field


MODES = ("ble", "simulate", "web")


@dataclass
class Settings:
    # 网络
    host: str = "0.0.0.0"
    port: int = 8787
    mode: str = "ble"  # ble=本机蓝牙(bleak) / simulate=模拟设备 / web=浏览器 Web Bluetooth 桥
    owner_token: str = ""

    # 全局限幅（手动 / 远程 API）
    max_suction: int = 100
    max_vibration: int = 100
    max_electric: int = 30

    # 声控模式专属限幅（再与上面的全局限幅取小）
    audio_max_suction: int = 100
    audio_max_vibration: int = 100
    audio_max_electric: int = 15

    # 设备保活 / 声控租约
    keepalive_interval: float = 10.0
    audio_lease_ttl: float = 1.6
    audio_watchdog_interval: float = 0.2

    # 邀请
    invite_ttl_minutes: int = 720

    # BLE
    write_response: str = "auto"  # auto / on / off
    init_frame: bool = False
    inter_frame_delay: float = 0.02

    # 启动后自动用默认浏览器打开主人链接
    open_browser: bool = False
    log_level: str = "INFO"

    def __post_init__(self) -> None:
        if self.mode not in MODES:
            raise ValueError(f"mode 必须是 {MODES} 之一")
        for name in ("max_suction", "max_vibration", "max_electric", "audio_max_suction",
                     "audio_max_vibration", "audio_max_electric"):
            value = getattr(self, name)
            if isinstance(value, bool) or not isinstance(value, int) or not 0 <= value <= 100:
                raise ValueError(f"{name} 必须是 0..100 的整数")
        if self.write_response not in ("auto", "on", "off"):
            raise ValueError("write_response 必须是 auto / on / off")

    def caps(self) -> dict[str, int]:
        return {
            "suction": self.max_suction,
            "vibration": self.max_vibration,
            "electric": self.max_electric,
        }

    def audio_caps(self) -> dict[str, int]:
        caps = self.caps()
        return {
            "suction": min(caps["suction"], self.audio_max_suction),
            "vibration": min(caps["vibration"], self.audio_max_vibration),
            "electric": min(caps["electric"], self.audio_max_electric),
        }
