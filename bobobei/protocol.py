"""SOSEXY / 啵啵贝 Pro 的 BLE 协议常量与 12 字节控制帧。

协议来自社区逆向（51enuxu/sosexy-ble-control、tutu-kitty/Toy-Relay-AI-mcp-SOSEXY、
29-Cu/succhia 等）：
    01 01 00 02 00 [主通道] 11 [强度 0..100] 00 [副通道] 11 01

三个马达各自独立，一帧只影响一个马达；写入特征为 0000ee03-...。
"""

from __future__ import annotations

import math

SERVICE_UUID = "0000ee01-0000-1000-8000-00805f9b34fb"
WRITE_CHAR_UUID = "0000ee03-0000-1000-8000-00805f9b34fb"
NOTIFY_CHAR_UUID = "0000ee02-0000-1000-8000-00805f9b34fb"

DEVICE_NAME_PREFIX = "SOSEXY"

MOTORS: tuple[str, ...] = ("suction", "vibration", "electric")
MOTOR_LABELS = {"suction": "吮吸", "vibration": "震动", "electric": "电流"}
MOTOR_LABELS_EN = {"suction": "Suction", "vibration": "Vibration", "electric": "Electric"}

#: 每个马达在主帧里的两个模式字节（Byte 5 / Byte 9）。
MOTOR_MODES: dict[str, tuple[int, int]] = {
    "suction": (0x07, 0x08),
    "vibration": (0x01, 0x02),
    "electric": (0x03, 0x04),
}

#: 部分实现会在连接后发送的 8 字节握手帧；失败可忽略。
INIT_FRAME = bytes([0x01, 0x01, 0x00, 0x01, 0x00, 0xC8, 0x11, 0x01])


def clamp_level(value: object, maximum: int = 100) -> int:
    """把强度夹到 0..maximum 的整数；非法输入抛 ValueError。bool 不算数字。"""
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise ValueError("强度必须是数字")
    if not math.isfinite(float(value)):
        raise ValueError("强度必须是有限数字")
    maximum = max(0, min(100, int(maximum)))
    return max(0, min(maximum, int(round(float(value)))))


def build_frame(motor: str, level: float) -> bytes:
    """构造某一路马达的 12 字节控制帧，强度始终限制在 0..100。"""
    if motor not in MOTOR_MODES:
        raise ValueError(f"未知马达: {motor!r}")
    if isinstance(level, bool) or not isinstance(level, (int, float)) or not math.isfinite(float(level)):
        raise ValueError("强度必须是有限数字")
    lvl = max(0, min(100, int(round(float(level)))))
    m1, m2 = MOTOR_MODES[motor]
    return bytes([0x01, 0x01, 0x00, 0x02, 0x00, m1, 0x11, lvl, 0x00, m2, 0x11, 0x01])


def describe_frame(motor: str, level: int) -> str:
    return f"{motor}={level}  [{build_frame(motor, level).hex(' ').upper()}]"
