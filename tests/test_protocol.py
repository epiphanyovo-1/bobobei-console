import math

import pytest

from bobobei.config import Settings
from bobobei.protocol import INIT_FRAME, build_frame, clamp_level


def test_frames_from_protocol_doc():
    assert build_frame("suction", 50).hex(" ").upper() == "01 01 00 02 00 07 11 32 00 08 11 01"
    assert build_frame("vibration", 30).hex(" ").upper() == "01 01 00 02 00 01 11 1E 00 02 11 01"
    assert build_frame("electric", 20).hex(" ").upper() == "01 01 00 02 00 03 11 14 00 04 11 01"


def test_frames_are_twelve_bytes_and_stop_at_zero():
    for motor in ("suction", "vibration", "electric"):
        frame = build_frame(motor, 0)
        assert len(frame) == 12
        assert frame[7] == 0
        assert frame[0:5] == bytes([1, 1, 0, 2, 0])
        assert frame[6] == 0x11 and frame[10] == 0x11 and frame[11] == 1


def test_build_frame_clamps_and_rounds():
    assert build_frame("vibration", 999)[7] == 100
    assert build_frame("vibration", -20)[7] == 0
    assert build_frame("vibration", 49.6)[7] == 50


@pytest.mark.parametrize("motor", ["unknown", "", "Suction"])
def test_unknown_motor_rejected(motor):
    with pytest.raises(ValueError):
        build_frame(motor, 10)


@pytest.mark.parametrize("bad", [True, False, "50", None, float("nan"), float("inf")])
def test_bad_levels_rejected(bad):
    with pytest.raises(ValueError):
        build_frame("suction", bad)


def test_clamp_level():
    assert clamp_level(150, 30) == 30
    assert clamp_level(-3, 30) == 0
    assert clamp_level(12.6, 30) == 13
    with pytest.raises(ValueError):
        clamp_level("x")


def test_init_frame():
    assert INIT_FRAME == bytes([0x01, 0x01, 0x00, 0x01, 0x00, 0xC8, 0x11, 0x01])


def test_settings_audio_caps_never_exceed_global_caps():
    s = Settings(max_electric=10, audio_max_electric=25, max_suction=80, audio_max_suction=100)
    assert s.caps() == {"suction": 80, "vibration": 100, "electric": 10}
    assert s.audio_caps() == {"suction": 80, "vibration": 100, "electric": 10}


def test_settings_validation():
    with pytest.raises(ValueError):
        Settings(mode="nope")
    with pytest.raises(ValueError):
        Settings(port=1, max_electric=101)
    with pytest.raises(ValueError):
        Settings(write_response="maybe")
