import pytest

from bobobei.engine import MotorController
from bobobei.transport import Transport, TransportError


class FakeTransport(Transport):
    def __init__(self):
        super().__init__()
        self.connected = True
        self.writes: list[tuple[str, int]] = []
        self.fail_motors: set[str] = set()
        self.device_state = {"suction": 0, "vibration": 0, "electric": 0}

    async def connect(self, target=None):
        self.connected = True

    async def disconnect(self):
        self.connected = False

    async def write(self, motor, level):
        if not self.connected:
            raise TransportError("未连接")
        if motor in self.fail_motors:
            raise TransportError("模拟写入失败")
        self.writes.append((motor, int(level)))
        self.device_state[motor] = int(level)


CAPS = {"suction": 80, "vibration": 90, "electric": 30}


@pytest.fixture
def engine():
    return MotorController(FakeTransport(), CAPS)


async def test_set_level_clamps_dedups_and_rounds(engine):
    assert await engine.set_level("suction", 150) == 80
    assert engine.snapshot() == {"suction": 80, "vibration": 0, "electric": 0}
    assert engine.transport.writes == [("suction", 80)]

    assert await engine.set_level("suction", 79.6) == 80  # rounds to same → no extra write
    assert engine.transport.writes == [("suction", 80)]

    assert await engine.set_level("suction", 50) == 50
    assert await engine.set_level("electric", 99) == 30
    assert await engine.set_level("vibration", -5) == 0
    assert engine.transport.writes == [("suction", 80), ("suction", 50), ("electric", 30)]


async def test_set_levels_order_change_detection_and_caps(engine):
    changed = await engine.set_levels({"vibration": 40, "suction": 55}, caps={"suction": 50, "vibration": 100, "electric": 0})
    assert changed is True
    assert engine.snapshot() == {"suction": 50, "vibration": 40, "electric": 0}
    assert engine.transport.writes == [("suction", 50), ("vibration", 40)]

    engine.transport.writes.clear()
    changed = await engine.set_levels({"suction": 50, "vibration": 40})
    assert changed is False
    assert engine.transport.writes == []

    changed = await engine.set_levels({"suction": 51})
    assert changed is True
    assert engine.transport.writes == [("suction", 51)]


async def test_reset_after_connect_writes_three_zeros(engine):
    engine.transport.writes.clear()
    engine.levels["suction"] = 60
    engine.applied["suction"] = 60
    await engine.reset_after_connect()
    assert engine.snapshot() == {"suction": 0, "vibration": 0, "electric": 0}
    assert engine.transport.writes == [("suction", 0), ("vibration", 0), ("electric", 0)]
    assert engine.transport.device_state == {"suction": 0, "vibration": 0, "electric": 0}


async def test_stop_all_forces_zero_even_if_already_zero(engine):
    engine.transport.writes.clear()
    errors = await engine.stop_all()
    assert errors == []
    assert engine.transport.writes == [("suction", 0), ("vibration", 0), ("electric", 0)]


async def test_stop_all_keeps_trying_other_channels(engine):
    await engine.set_level("suction", 60)
    await engine.set_level("vibration", 50)
    await engine.set_level("electric", 20)
    engine.transport.fail_motors.add("vibration")
    engine.transport.writes.clear()
    errors = await engine.stop_all()
    assert len(errors) == 1 and "vibration" in errors[0]
    assert engine.transport.writes == [("suction", 0), ("electric", 0)]
    assert engine.snapshot() == {"suction": 0, "vibration": 0, "electric": 0}
    assert engine.applied["vibration"] is None
    assert engine.applied["suction"] == 0 and engine.applied["electric"] == 0


async def test_keepalive_resends_current_values_including_zero(engine):
    await engine.set_level("vibration", 33)
    engine.transport.writes.clear()
    await engine.keepalive()
    assert engine.transport.writes == [("suction", 0), ("vibration", 33), ("electric", 0)]


async def test_disconnected_engine_errors_and_mark_disconnected(engine):
    await engine.set_level("suction", 40)
    engine.transport.connected = False
    with pytest.raises(TransportError):
        await engine.set_level("suction", 10)
    engine.mark_disconnected()
    assert engine.snapshot() == {"suction": 0, "vibration": 0, "electric": 0}
    # stop_all on disconnected transport zeroes local state but writes nothing
    engine.transport.writes.clear()
    assert await engine.stop_all() == []
    assert engine.transport.writes == []
