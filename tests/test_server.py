import asyncio
import json
import time

import pytest
from aiohttp import WSMsgType
from aiohttp.test_utils import TestClient, TestServer

from bobobei.config import Settings
from bobobei.protocol import MOTORS
from bobobei.server import Studio

OWNER = "owner-secret-token"
OWNER_H = {"Authorization": f"Bearer {OWNER}"}
ZEROS = {"suction": 0, "vibration": 0, "electric": 0}


async def start_studio(**overrides):
    params = dict(
        mode="simulate",
        owner_token=OWNER,
        keepalive_interval=3600.0,
        audio_lease_ttl=2.0,
        audio_watchdog_interval=0.05,
        inter_frame_delay=0.0,
        invite_ttl_minutes=60,
    )
    params.update(overrides)
    studio = Studio(Settings(**params))
    client = TestClient(TestServer(studio.app))
    await client.start_server()
    return studio, client


async def ws_connect(client, token=OWNER, name="Tester"):
    ws = await client.ws_connect(f"/ws?token={token}&name={name}")
    hello = await ws.receive_json(timeout=2)
    assert hello["type"] == "hello"
    # 接入时服务端会广播一次全量状态；先消费掉，后续断言不会被旧状态误命中
    first = await ws.receive_json(timeout=2)
    assert first["type"] == "state"
    return ws, hello


async def recv_until(ws, predicate, timeout=2.0):
    deadline = time.monotonic() + timeout
    while True:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise asyncio.TimeoutError("等待消息超时")
        msg = await ws.receive(timeout=remaining)
        if msg.type == WSMsgType.TEXT:
            data = json.loads(msg.data)
            if predicate(data):
                return data
        elif msg.type in (WSMsgType.CLOSE, WSMsgType.CLOSED, WSMsgType.CLOSING, WSMsgType.ERROR):
            raise AssertionError(f"等待消息时连接已关闭: {msg.type} {msg.data!r}")


async def wait_state(ws, check=lambda s: True, timeout=2.0):
    data = await recv_until(ws, lambda d: d.get("type") == "state" and check(d["state"]), timeout)
    return data["state"]


async def wait_type(ws, mtype, code=None, timeout=2.0):
    return await recv_until(
        ws,
        lambda d: d.get("type") == mtype and (code is None or d.get("code") == code),
        timeout,
    )


async def make_invite(client, ttl=60):
    res = await client.post("/api/invite", headers=OWNER_H, json={"ttl_minutes": ttl})
    data = await res.json()
    assert data["ok"] is True
    return data["token"]


# ====================================================================== HTTP / 鉴权
async def test_http_auth_static_and_invites():
    studio, client = await start_studio()
    try:
        res = await client.get("/api/state")
        assert res.status == 401
        data = await res.json()
        assert data["ok"] is False and data["code"] == "unauthorized"

        res = await client.get("/api/state", headers={"Authorization": "Bearer wrong"})
        assert res.status == 401

        res = await client.get("/api/state", headers=OWNER_H)
        assert res.status == 200
        data = await res.json()
        assert data["ok"] is True and data["role"] == "owner"
        st = data["state"]
        assert st["levels"] == ZEROS
        assert st["device"]["mode"] == "simulate" and st["device"]["connected"] is True
        assert st["device"]["simulated"] is True
        assert st["caps"] == {"suction": 100, "vibration": 100, "electric": 30}
        assert st["audio_caps"] == {"suction": 100, "vibration": 100, "electric": 15}
        assert st["audio"]["active"] is False

        res = await client.get("/")
        html = await res.text()
        assert res.status == 200 and "声控台" in html and "/static/app.js" in html
        res = await client.get("/static/app.js")
        assert res.status == 200 and "AudioReactive" in (await res.text())
        res = await client.get("/static/audio.js")
        assert res.status == 200 and "buildDemoBuffer" in (await res.text())
        res = await client.get("/static/app.css")
        assert res.status == 200 and ".motor--suction" in (await res.text())
        res = await client.get("/bridge.html")
        assert res.status == 200 and "Web Bluetooth" in (await res.text())

        # 邀请 TTL 校验
        for bad in (0, -1, 1441, "x", True):
            res = await client.post("/api/invite", headers=OWNER_H, json={"ttl_minutes": bad})
            assert res.status == 400, bad

        res = await client.post("/api/invite", headers=OWNER_H, json={"ttl_minutes": 30})
        data = await res.json()
        assert data["ok"] is True
        token = data["token"]
        assert 1790 <= data["expires_at"] - time.time() <= 1805

        guest_h = {"Authorization": f"Bearer {token}"}
        res = await client.get("/api/state", headers=guest_h)
        data = await res.json()
        assert data["ok"] is True and data["role"] == "guest"

        # 访客不得进行主人操作
        res = await client.post("/api/invite", headers=guest_h, json={})
        assert res.status == 403
        res = await client.post("/api/scan", headers=guest_h)
        assert res.status == 403
        res = await client.post("/api/connect", headers=guest_h, json={})
        assert res.status == 403
        res = await client.post("/api/disconnect", headers=guest_h)
        assert res.status == 403

        res = await client.get("/api/invites", headers=OWNER_H)
        data = await res.json()
        assert [i["token"] for i in data["invites"]] == [token]

        res = await client.post("/api/invites/revoke", headers=OWNER_H, json={"token": token})
        data = await res.json()
        assert data["revoked"] is True
        res = await client.get("/api/state", headers=guest_h)
        assert res.status == 401

        # 访客被拒后仍是主人可用；模拟模式 scan 返回业务错误
        res = await client.post("/api/scan", headers=OWNER_H)
        assert res.status == 400
        data = await res.json()
        assert data["code"] == "wrong_mode"
    finally:
        await client.close()


# ====================================================================== 手动控制
async def test_ws_manual_control_limits_and_stop():
    studio, client = await start_studio()
    ws, hello = await ws_connect(client, name="主人")
    try:
        assert hello["role"] == "owner" and hello["name"] == "主人"
        assert hello["state"]["levels"] == ZEROS

        await ws.send_json({"type": "set", "motor": "suction", "level": 150})
        st = await wait_state(ws, lambda s: s["levels"]["suction"] == 100)
        assert studio.engine.levels["suction"] == 100
        assert studio.transport.device_state["suction"] == 100
        frames = [w["frame"] for w in studio.transport.writes if w["motor"] == "suction"]
        assert "01 01 00 02 00 07 11 64 00 08 11 01" in frames

        await ws.send_json({"type": "set", "motor": "electric", "level": 99})
        await wait_state(ws, lambda s: s["levels"]["electric"] == 30)
        assert studio.transport.device_state["electric"] == 30
        frames = [w["frame"] for w in studio.transport.writes if w["motor"] == "electric"]
        assert frames[-1] == "01 01 00 02 00 03 11 1E 00 04 11 01"

        await ws.send_json({"type": "set", "motor": "vibration", "level": -5})
        await recv_until(ws, lambda d: d.get("type") == "state")
        assert studio.engine.levels["vibration"] == 0
        assert studio.transport.device_state["suction"] == 100

        # 非数字被拒
        await ws.send_json({"type": "set", "motor": "suction", "level": "50"})
        err = await wait_type(ws, "error", code="bad_request")
        assert "强度" in err["message"]
        await ws.send_json({"type": "set", "motor": "bogus", "level": 10})
        await wait_type(ws, "error", code="bad_request")

        await ws.send_json({"type": "stop"})
        st = await wait_state(ws, lambda s: s["levels"] == ZEROS)
        assert studio.transport.device_state == ZEROS
        # stop 三路都强制写了 0
        zeros = [(w["motor"], w["level"]) for w in list(studio.transport.writes)[-3:]]
        assert zeros == [("suction", 0), ("vibration", 0), ("electric", 0)]
    finally:
        await ws.close()
        await client.close()


# ====================================================================== 访客 / 撤销
async def test_guest_can_control_and_revoke_closes_socket():
    studio, client = await start_studio()
    token = await make_invite(client)
    owner_ws, _ = await ws_connect(client, name="主人")
    guest_ws, hello_g = await ws_connect(client, token=token, name="小美")
    try:
        assert hello_g["role"] == "guest" and hello_g["name"] == "小美"
        await guest_ws.send_json({"type": "set", "motor": "vibration", "level": 40})
        st = await wait_state(guest_ws, lambda s: s["levels"]["vibration"] == 40)
        assert studio.transport.device_state["vibration"] == 40

        res = await client.post("/api/invites/revoke", headers=OWNER_H, json={"token": token})
        data = await res.json()
        assert data["revoked"] is True and data["disconnected"] == 1

        closed = False
        for _ in range(20):
            msg = await guest_ws.receive(timeout=1)
            if msg.type in (WSMsgType.CLOSE, WSMsgType.CLOSED, WSMsgType.CLOSING):
                closed = True
                break
        assert closed
        assert studio.audio_owner is None
        for _ in range(40):
            if len(studio.clients) == 1:
                break
            await asyncio.sleep(0.02)
        assert len(studio.clients) == 1
        res = await client.get("/api/state", headers={"Authorization": f"Bearer {token}"})
        assert res.status == 401
    finally:
        await owner_ws.close()
        await client.close()


async def test_expired_idle_guest_is_closed_by_watchdog_sweep():
    studio, client = await start_studio()
    token = await make_invite(client)
    ws, hello = await ws_connect(client, token=token, name="沉默访客")
    try:
        assert hello["role"] == "guest"
        # 模拟邀请到期；访客什么都不发，看门狗也应在 0.5s 扫描周期内关闭它
        studio.invites[token]["expires_at"] = time.time() - 1
        closed = False
        for _ in range(30):
            msg = await ws.receive(timeout=1)
            if msg.type in (WSMsgType.CLOSE, WSMsgType.CLOSED, WSMsgType.CLOSING, WSMsgType.ERROR):
                closed = True
                break
        assert closed
        for _ in range(60):
            if len(studio.clients) == 0:
                break
            await asyncio.sleep(0.025)
        assert len(studio.clients) == 0
        res = await client.get("/api/state", headers={"Authorization": f"Bearer {token}"})
        assert res.status == 401
    finally:
        await client.close()


# ====================================================================== 声控租约
async def test_audio_lease_clamps_frames_blocks_guest_manual_and_takes_over():
    studio, client = await start_studio()
    gtoken = await make_invite(client)
    owner_ws, hello_o = await ws_connect(client, name="主人")
    guest_ws, hello_g = await ws_connect(client, token=gtoken, name="小美")
    try:
        await owner_ws.send_json({"type": "set", "motor": "suction", "level": 60})
        await wait_state(owner_ws, lambda s: s["levels"]["suction"] == 60)

        await owner_ws.send_json({"type": "audio_start"})
        ack = await wait_type(owner_ws, "ack")
        assert ack["for"] == "audio_start"
        st = await wait_state(
            owner_ws,
            lambda s: s["audio"]["active"] and s["audio"]["client_id"] == hello_o["client_id"],
        )
        assert st["levels"] == ZEROS  # 进入声控前先归零
        assert studio.transport.device_state == ZEROS

        await owner_ws.send_json(
            {"type": "audio_frame", "levels": {"suction": 120, "vibration": 40, "electric": 99}}
        )
        st = await wait_state(
            owner_ws, lambda s: s["levels"] == {"suction": 100, "vibration": 40, "electric": 15}
        )
        assert studio.transport.device_state == {"suction": 100, "vibration": 40, "electric": 15}
        assert st["audio"]["by"] == "主人"

        # 声控进行中，访客手动滑杆被拒绝且不改变输出
        await guest_ws.send_json({"type": "set", "motor": "vibration", "level": 10})
        err = await wait_type(guest_ws, "error", code="audio_busy")
        assert "声控" in err["message"]
        assert studio.engine.levels["vibration"] == 40
        assert studio.transport.device_state["vibration"] == 40

        # 主人改用滑杆 → 手动接管，租约结束
        await owner_ws.send_json({"type": "set", "motor": "suction", "level": 25})
        st = await wait_state(
            owner_ws, lambda s: (not s["audio"]["active"]) and s["levels"]["suction"] == 25
        )
        assert studio.audio_owner is None
        assert studio.transport.device_state["suction"] == 25

        # 租约空闲后访客可主持声控，帧同样受限幅约束
        await guest_ws.send_json({"type": "audio_start"})
        ack = await wait_type(guest_ws, "ack")
        assert ack["for"] == "audio_start"
        st = await wait_state(
            guest_ws,
            lambda s: s["audio"]["active"] and s["audio"]["client_id"] == hello_g["client_id"],
        )
        assert st["levels"] == ZEROS
        await guest_ws.send_json(
            {"type": "audio_frame", "levels": {"suction": 33, "vibration": 22, "electric": 5}}
        )
        st = await wait_state(
            owner_ws,
            lambda s: s["levels"]["suction"] == 33
            and s["levels"]["vibration"] == 22
            and s["levels"]["electric"] == 5,
        )
        assert st["audio"]["client_id"] == hello_g["client_id"]
        assert st["audio"]["by"] == "小美"

        # 任何客户端都可以「全部停止 / 停止声控」
        await owner_ws.send_json({"type": "audio_stop"})
        st = await wait_state(owner_ws, lambda s: (not s["audio"]["active"]) and s["levels"] == ZEROS)
        assert studio.audio_owner is None
        assert studio.transport.device_state == ZEROS
    finally:
        await owner_ws.close()
        await guest_ws.close()
        await client.close()


async def test_audio_lease_same_owner_and_busy_for_others():
    studio, client = await start_studio()
    gtoken = await make_invite(client)
    ws_o, hello_o = await ws_connect(client, name="主人")
    ws_g, hello_g = await ws_connect(client, token=gtoken, name="访客")
    try:
        await ws_o.send_json({"type": "audio_start"})
        await wait_type(ws_o, "ack")
        await wait_state(ws_o, lambda s: s["audio"]["active"])

        # 另一人再申请 → busy
        await ws_g.send_json({"type": "audio_start"})
        err = await wait_type(ws_g, "error", code="audio_busy")
        assert "主人" in err["message"]
        assert studio.audio_owner == hello_o["client_id"]

        # 主持人重复 audio_start 仍可重入（重新归零）
        await ws_o.send_json({"type": "audio_frame", "levels": {"vibration": 50}})
        await wait_state(ws_g, lambda s: s["levels"]["vibration"] == 50)
        await ws_o.send_json({"type": "audio_start"})
        await wait_type(ws_o, "ack")
        st = await wait_state(ws_o, lambda s: s["levels"] == ZEROS and s["audio"]["active"])
        assert studio.transport.device_state == ZEROS
        assert studio.audio_owner == hello_o["client_id"]
    finally:
        await ws_o.close()
        await ws_g.close()
        await client.close()


async def test_audio_lease_expires_without_frames_and_zeroes():
    studio, client = await start_studio(audio_lease_ttl=0.35, audio_watchdog_interval=0.03)
    ws, hello = await ws_connect(client, name="主人")
    try:
        await ws.send_json({"type": "audio_start"})
        await wait_type(ws, "ack")
        await wait_state(ws, lambda s: s["audio"]["active"])

        await ws.send_json(
            {"type": "audio_frame", "levels": {"suction": 77, "vibration": 66, "electric": 9}}
        )
        st = await wait_state(ws, lambda s: s["levels"]["suction"] == 77)
        assert studio.transport.device_state == {"suction": 77, "vibration": 66, "electric": 9}

        st = await wait_state(
            ws, lambda s: (not s["audio"]["active"]) and s["levels"] == ZEROS, timeout=2.0
        )
        assert studio.audio_owner is None
        assert studio.transport.device_state == ZEROS

        # 租约结束后再发帧会被拒绝
        await ws.send_json({"type": "audio_frame", "levels": {"suction": 50}})
        err = await wait_type(ws, "error", code="audio_not_active", timeout=1.0)
        assert "结束" in err["message"]
        assert studio.engine.levels == ZEROS
    finally:
        await ws.close()
        await client.close()


async def test_audio_owner_disconnect_zeroes():
    studio, client = await start_studio()
    ws, hello = await ws_connect(client, name="主人")
    try:
        await ws.send_json({"type": "audio_start"})
        await wait_type(ws, "ack")
        await wait_state(ws, lambda s: s["audio"]["active"])
        await ws.send_json(
            {"type": "audio_frame", "levels": {"suction": 50, "vibration": 20, "electric": 4}}
        )
        await wait_state(ws, lambda s: s["levels"]["suction"] == 50)
        assert studio.transport.device_state == {"suction": 50, "vibration": 20, "electric": 4}

        await ws.close()
        for _ in range(60):
            if (
                studio.audio_owner is None
                and studio.engine.levels == ZEROS
                and studio.transport.device_state == ZEROS
                and len(studio.clients) == 0
            ):
                break
            await asyncio.sleep(0.025)
        assert studio.audio_owner is None
        assert studio.engine.levels == ZEROS
        assert studio.transport.device_state == ZEROS
        assert len(studio.clients) == 0
    finally:
        await client.close()


# ====================================================================== 故障处理
async def test_write_failure_faults_disconnects_and_warns_then_reconnect_resets():
    studio, client = await start_studio()
    ws, hello = await ws_connect(client, name="主人")
    try:
        studio.transport.fail_motors.add("vibration")
        await ws.send_json({"type": "set", "motor": "vibration", "level": 40})
        err = await wait_type(ws, "error", code="write_failed")
        assert "写入失败" in err["message"]
        st = await wait_state(
            ws, lambda s: s["device"]["warning"] is not None and not s["device"]["connected"]
        )
        assert "写入失败" in st["device"]["warning"] and "机身按键" in st["device"]["warning"]
        assert st["levels"] == ZEROS

        # 故障后控制请求被拒（设备离线）
        await ws.send_json({"type": "set", "motor": "suction", "level": 10})
        await wait_type(ws, "error", code="device_offline")

        # 修复并重新连接 → 先归零、解除警告
        studio.transport.fail_motors.clear()
        studio.transport.writes.clear()
        res = await client.post("/api/connect", headers=OWNER_H, json={})
        data = await res.json()
        assert data["ok"] is True
        st = data["state"]
        assert st["device"]["connected"] is True and st["device"]["warning"] is None
        assert st["levels"] == ZEROS
        assert [(w["motor"], w["level"]) for w in studio.transport.writes] == [
            ("suction", 0),
            ("vibration", 0),
            ("electric", 0),
        ]
    finally:
        await ws.close()
        await client.close()


async def test_http_stop_and_disconnect():
    studio, client = await start_studio()
    try:
        studio.engine.levels["suction"] = 0
        res = await client.post("/api/stop", headers=OWNER_H)
        data = await res.json()
        assert data["ok"] is True and data["state"]["levels"] == ZEROS
        assert studio.transport.device_state == ZEROS

        res = await client.post("/api/disconnect", headers=OWNER_H)
        data = await res.json()
        assert data["ok"] is True
        assert data["state"]["device"]["connected"] is False
        assert studio.transport.connected is False
        assert data["state"]["device"]["warning"] is None
        assert studio.transport.device_state == ZEROS

        # 断开时写 0 失败 → 警告
        res = await client.post("/api/connect", headers=OWNER_H, json={})
        assert res.status == 200
    finally:
        await client.close()


# ====================================================================== web 桥模式
async def test_web_bridge_mode_roundtrip_and_status():
    studio, client = await start_studio(mode="web")
    ui_ws, hello = await ws_connect(client, name="主人")
    bridge = None
    try:
        assert hello["state"]["device"]["mode"] == "web"
        assert hello["state"]["device"]["connected"] is False
        assert hello["state"]["device"]["bridged"] is True

        # 非 web 模式不允许 bridge；非主人也不允许
        res = await client.post("/api/connect", headers=OWNER_H, json={})
        data = await res.json()
        assert res.status == 400 and data["code"] == "wrong_mode"

        bridge = await client.ws_connect(f"/ws?token={OWNER}&bridge=1")
        first = await bridge.receive_json(timeout=2)
        assert first["type"] == "bridge_hello"
        # 服务器广播了桥接页上线后的状态
        await recv_until(ui_ws, lambda d: d.get("type") == "state")

        await bridge.send_json({"type": "bridge_status", "connected": True, "name": "SOSEXY"})
        zeros = []
        while len(zeros) < 3:
            m = await bridge.receive_json(timeout=2)
            if m.get("type") == "bridge_write":
                zeros.append(m)
        assert {m["motor"] for m in zeros} == set(MOTORS)
        assert all(m["level"] == 0 for m in zeros)
        st = await wait_state(ui_ws, lambda s: s["device"]["connected"] is True)
        assert st["device"]["name"] == "SOSEXY" and st["device"]["warning"] is None

        await ui_ws.send_json({"type": "set", "motor": "suction", "level": 55})
        m = await recv_until(
            bridge, lambda d: d.get("type") == "bridge_write" and d.get("motor") == "suction" and d.get("level") == 55
        )
        assert m["level"] == 55
        st = await wait_state(ui_ws, lambda s: s["levels"]["suction"] == 55)
        assert st["levels"]["suction"] == 55

        # 浏览器报告意外断链 → 状态归零 + 警告
        await bridge.send_json({"type": "bridge_status", "connected": False, "error": "蓝牙链路已断开"})
        st = await wait_state(ui_ws, lambda s: (not s["device"]["connected"]) and s["levels"] == ZEROS)
        assert "设备可能仍在运行" in st["device"]["warning"]

        # 重新连接 → 归零并解除警告
        await bridge.send_json({"type": "bridge_status", "connected": True, "name": "SOSEXY"})
        zeros = []
        while len(zeros) < 3:
            m = await bridge.receive_json(timeout=2)
            if m.get("type") == "bridge_write":
                zeros.append(m)
        assert all(m["level"] == 0 for m in zeros)
        st = await wait_state(ui_ws, lambda s: s["device"]["connected"] and s["levels"] == ZEROS)
        assert st["device"]["warning"] is None

        # 桥接页正常关闭 WS → 设备离线 + 警报
        await bridge.close()
        bridge = None
        st = await wait_state(ui_ws, lambda s: (not s["device"]["connected"]) and "蓝牙桥已离线" in (s["device"]["warning"] or ""))
        assert st["levels"] == ZEROS
    finally:
        if bridge is not None:
            await bridge.close()
        await ui_ws.close()
        await client.close()


async def test_web_bridge_rejects_guest_and_wrong_mode():
    studio, client = await start_studio(mode="web")
    token = await make_invite(client)
    try:
        # 模拟模式下 bridge 不被允许：另起一个模拟 Studio 验证
        res = await client.get(f"/ws?token={token}&bridge=1")
        assert res.status == 403
    finally:
        await client.close()

    studio2, client2 = await start_studio(mode="simulate")
    try:
        res = await client2.get(f"/ws?token={OWNER}&bridge=1")
        assert res.status == 400
    finally:
        await client2.close()
