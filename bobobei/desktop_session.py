"""Windows desktop sessions. Heart rate samples never leave memory."""
import asyncio
import json
import logging
import time
from pathlib import Path

from .desktop_games import data_dir
from .server import Studio, ApiError, _ok, _read_json

log = logging.getLogger("desktop.session")
SERVICE = "0000180d-0000-1000-8000-00805f9b34fb"
MEASUREMENT = "00002a37-0000-1000-8000-00805f9b34fb"
DEFAULT = [5, 15, 5, 15, 0, 0, 60, 150]
NAMES = dict(heart="心动模式", mole="打地鼠", snake="贪吃蛇", match3="消消乐",
             flap="扑翅", jump="跳一跳", edgeing="寸止模式")


def read(name, default):
    try:
        value = json.loads((data_dir()/name).read_text("utf-8"))
        return value if isinstance(value, list) else default
    except (OSError, ValueError):
        return default


def save(name, data):
    path = data_dir()/name
    try:
        path.parent.mkdir(parents=True, exist_ok=True)
        tmp = path.with_suffix(".tmp")
        tmp.write_text(json.dumps(data, ensure_ascii=False), "utf-8")
        tmp.replace(path)
        return True
    except OSError:
        log.exception("无法保存 %s", name)
        return False


def decode(data):
    if len(data) < 2 or data[0] & 6 == 4:
        return None
    n = 2 if data[0] & 1 else 1
    if len(data) <= n:
        return None
    rate = int.from_bytes(data[1:n+1], "little")
    return rate if 30 <= rate <= 250 else None


def valid(c):
    return (isinstance(c, list) and len(c) == 8 and all(type(x) is int for x in c)
            and 1 <= c[6] <= 3600 and 31 <= c[7] <= 180
            and all(0 <= c[i] <= c[i+1] <= limit for i, limit in [(0,100),(2,100),(4,15)])
            and any(c[1:6:2]))


def level(base, cap, origin, bpm, limit, previous):
    if bpm >= limit or origin >= limit:
        return 0
    target = (base*bpm/origin if bpm <= origin else
              base+(cap-base)*(bpm-origin)/(limit-origin))
    return min(cap, int(target+0.5), previous+2)


class DesktopStudio(Studio):
    def __init__(self, settings):
        super().__init__(settings)
        self.records = read("play_records.json", [])[:1000]
        self.sessions = {}
        self.persisted = True
        modes = json.loads((Path(__file__).parent/"desktop/modes.json").read_text("utf-8"))
        self.names = {**NAMES, **{"traditional:"+m["key"]: "传统模式 · "+m["name"] for m in modes["modes"]}}
        self.sensor = None
        self.found = {}
        self.generation = 0
        self.rate = self.last = 0
        self.sensor_status = "手环未连接"
        self.summary = ""
        self.reason = ""
        self.current = [0,0,0]
        self.wake = asyncio.Event()
        self.trip = ""
        self.worker = None
        self.config = read("heart.json", DEFAULT)
        if not valid(self.config):
            self.config = DEFAULT
        self.app.router.add_get("/api/desktop/records", self.history)
        self.app.router.add_delete("/api/desktop/records", self.history)
        self.app.router.add_post("/api/desktop/heart/{action}", self.heart)

    def track(self, key, name):
        self.finish(key, "切换模式")
        self.sessions[key] = (name, int(time.time()*1000), time.monotonic())

    def finish(self, key, reason):
        if key not in self.sessions:
            return
        name, start, stamp = self.sessions.pop(key)
        self.records.insert(0, dict(project=name, time=start, outcome=reason,
                                   durationMs=int((time.monotonic()-stamp)*1000)))
        del self.records[1000:]
        # Do not block the stop command on disk I/O.
        asyncio.get_running_loop().call_soon(self.flush_records)

    def flush_records(self):
        self.persisted = save("play_records.json", self.records)

    async def history(self, request):
        self._need(request, ("owner",))
        if request.method == "DELETE":
            if not save("play_records.json", []):
                raise ApiError(500, "清空失败，请检查本地目录权限")
            self.records.clear()
            self.persisted = True
        return _ok(records=self.records, persisted=self.persisted)

    async def _api_desktop_stop(self, request):
        self._need(request, ("owner",))
        body = await _read_json(request, optional=True)
        async with self._control_lock:
            mode = self.desktop_mode
            if mode in ("mole","snake","match3","flap","jump") and body.get("mode") == mode:
                self.summary = str(body.get("result") or "")[:120]
            errors = await self._stop_all_locked("desktop_stop")
            return _ok(levels=self.engine.snapshot(), errors=errors)

    def _clear_audio_locked(self):
        self.finish("audio", "采集结束")
        super()._clear_audio_locked()

    def _clear_desktop_locked(self):
        if self.desktop_mode == "heart":
            self.reason = self.trip or "已停止"
            self.current = [0,0,0]
            self.wake.set()
        outcome = self.reason if self.desktop_mode == "heart" else (self.summary or "已结束")
        self.summary = ""
        if self.desktop_mode and time.monotonic() > self.desktop_deadline:
            outcome = "控制连接超时"
        if not self.transport.connected:
            outcome = "设备断开"
            self.finish("link", outcome)
        if self.desktop_mode == "heart":
            self.reason = outcome
        self.finish("mode", outcome)
        super()._clear_desktop_locked()

    async def _after_connected_locked(self):
        await super()._after_connected_locked()
        self.track("link", "设备连接")

    async def _on_cleanup(self, app):
        await super()._on_cleanup(app)
        await self.drop()

    async def drop(self):
        self.generation += 1
        old, self.sensor = self.sensor, None
        self.last = self.rate = 0
        self.sensor_status = "手环未连接"
        if old:
            try:
                await asyncio.wait_for(old.disconnect(), 5)
            except Exception:
                log.warning("手环断开超时")

    def sample(self, generation, value):
        if generation != self.generation:
            return
        now = time.monotonic()
        if self.desktop_mode == "heart" and not self.trip:
            if not value or now-self.last >= 4:
                self.trip = "心率信号中断"
            elif value >= self.config[7]:
                self.trip = "已达到危险心率阈值"
        self.rate, self.last = value or 0, now
        self.sensor_status = "已连接心率广播" if value else "心率无效或连接中断"
        self.wake.set()

    async def scan(self):
        await self.drop()
        self.found.clear()
        gen = self.generation
        from bleak import BleakScanner
        try:
            results = await BleakScanner.discover(timeout=5, service_uuids=[SERVICE], return_adv=True)
        except Exception as exc:
            raise ApiError(409, "扫描失败，请检查 Windows 蓝牙和权限") from exc
        if gen != self.generation:
            return []
        self.found = {addr: dev for addr,(dev,adv) in results.items() if SERVICE in adv.service_uuids}
        return [dict(address=a, name=(d.name or "心率设备")+" · "+a[-5:]) for a,d in self.found.items()]

    async def connect_band(self, addr):
        if addr not in self.found:
            raise ApiError(400, "请重新扫描手环")
        await self.drop()
        gen = self.generation
        from bleak import BleakClient
        client = BleakClient(self.found[addr], disconnected_callback=lambda _: self.sample(gen,None))
        self.sensor = client
        self.sensor_status = "等待心率数据"
        try:
            await asyncio.wait_for(client.connect(), 15)
            await asyncio.wait_for(client.start_notify(MEASUREMENT, lambda _, data: self.sample(gen,decode(data))), 8)
            if self.generation != gen:
                await client.disconnect()
            else:
                asyncio.get_running_loop().call_later(15, self.check_first_sample, gen)
        except Exception as exc:
            if self.generation == gen:
                await self.drop()
            raise ApiError(409, "无法订阅心率，请检查手环广播和连接状态") from exc

    def check_first_sample(self, gen):
        if self.generation == gen and not self.rate:
            self.sensor_status = "未收到心率，请检查手环佩戴和广播后重新搜索"

    def status(self):
        now = time.monotonic()
        running = self.desktop_mode == "heart"
        fresh = self.rate and now-self.last < 4
        return _ok(running=running, bpm=self.rate if fresh else 0, config=self.config,
                   message=self.reason, sensor="心率信号中断" if self.rate and not fresh else self.sensor_status,
                   remain=max(0,int(self.until-now+0.999)) if running else 0,
                   origin=self.origin if running else 0, levels=self.current,
                   simulate=self.settings.mode=="simulate", connected=self.transport.connected)

    async def heart(self, request):
        self._need(request, ("owner",))
        action = request.match_info["action"]
        body = await _read_json(request, optional=True)
        if action in ("scan","connect"):
            if self.desktop_mode == "heart":
                raise ApiError(409, "请先停止心动模式")
            if self.settings.mode != "ble":
                raise ApiError(409, "请在蓝牙直连模式下连接手环")
            if action == "scan":
                return _ok(devices=await self.scan())
            await self.connect_band(body.get("address"))
        elif action == "demo" and self.settings.mode == "simulate":
            bpm = body.get("bpm")
            if type(bpm) is not int or not 30 <= bpm <= 250:
                raise ApiError(400, "无效模拟心率")
            self.sample(self.generation, bpm)
            self.sensor_status = "模拟心率 · 仅演示"
        elif action in ("stop","leave"):
            async with self._control_lock:
                if self.desktop_mode == "heart":
                    await self.halt("已紧急停止" if action=="stop" else "离开心动模式")
            if action=="leave":
                await self.drop()
                self.found.clear()
        elif action == "start":
            async with self._control_lock:
                c = body.get("config")
                if not valid(c):
                    raise ApiError(400, "请检查强度范围、时长和心率阈值，基础值不能超过上限")
                if self.settings.mode not in ("ble","simulate") or not self.transport.connected:
                    raise ApiError(409, "请先在声控台直连设备")
                if self.audio_owner or self.desktop_mode or any(self.engine.snapshot().values()):
                    raise ApiError(409, "请先停止其他输出")
                if not self.rate or time.monotonic()-self.last >= 4 or self.rate >= c[7]:
                    raise ApiError(409, "需有效手环心率，且低于危险心率阈值")
                if any(c[i*2+1]>self.engine.caps[m] for i,m in enumerate(("suction","vibration","electric"))):
                    raise ApiError(400, "上限超过电脑端允许范围")
                self.config = c
                self.reason = self.trip = ""
                self.origin = self.rate
                self.current = c[:6:2]
                self.desktop_mode = "heart"
                self.track("mode", "心动模式")
                self.until = time.monotonic()+c[6]
                self.desktop_deadline = time.monotonic()+3
                self.worker = asyncio.create_task(self.run_heart())
                save("heart.json", c)
        elif action == "state":
            if self.desktop_mode=="heart" and body.get("active") is True and self.desktop_deadline>time.monotonic():
                self.desktop_deadline=time.monotonic()+3
        else:
            raise ApiError(400, "未知操作")
        return self.status()

    async def halt(self, reason):
        self.trip = reason
        errors = await self._stop_all_locked("heart")
        if errors or not self.transport.connected:
            self.reason = "无法确认归零，请立即检查设备电源"

    async def run_heart(self):
        # Refreshes from the visible page extend only the UI lease, never the sensor deadline.
        pulse = next_step = 0
        try:
            while self.worker is asyncio.current_task() and self.desktop_mode=="heart":
                self.wake.clear()
                async with self._control_lock:
                    if self.worker is not asyncio.current_task() or self.desktop_mode!="heart":
                        return
                    now = time.monotonic()
                    if self.trip or now>=self.until or now>=self.desktop_deadline or now-self.last>=4:
                        await self.halt(self.trip or ("时间到" if now>=self.until else
                                        "控制连接超时" if now>=self.desktop_deadline else "心率信号中断"))
                        return
                    if now>=next_step:
                        if next_step:
                            c=self.config
                            self.current=[level(c[i],c[i+1],self.origin,self.rate,c[7],self.current[i//2])
                                          for i in (0,2,4)]
                        next_step=now+0.7
                        pulse=now+0.075
                        s,v,e=self.current
                        await self.engine.set_levels(dict(suction=s,vibration=v,electric=e))
                    elif now>=pulse and self.engine.levels["electric"]:
                        await self.engine.set_level("electric",0)
                try:
                    await asyncio.wait_for(self.wake.wait(),0.015 if self.engine.levels["electric"] else 0.05)
                except asyncio.TimeoutError:
                    pass
        except Exception:
            log.exception("心动模式写入异常")
            async with self._control_lock:
                if self.worker is asyncio.current_task() and self.desktop_mode=="heart":
                    await self.halt("设备写入失败")
