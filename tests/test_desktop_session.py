import asyncio
import pytest
from aiohttp.test_utils import TestClient, TestServer
from bobobei.config import Settings
from bobobei.desktop_session import DesktopStudio, DEFAULT, decode, valid, level


def test_rate_packets():
    assert decode(bytes([6,80])) == 80
    assert decode(bytes([1,160,0])) == 160
    for data in (b"", bytes([1,88]), bytes([4,90]), bytes([0,0]),bytes([0,255])):
        assert decode(data) is None


def test_profile():
    assert valid(DEFAULT)
    assert valid(DEFAULT[:-1]+[180])
    assert not valid(DEFAULT[:-1]+[181])
    assert not valid([99,5]+DEFAULT[2:])
    assert not valid(DEFAULT[:5]+[16,60,150])
    assert level(5,15,80,120,150,5)==7
    assert level(5,15,80,60,150,10)==4
    assert level(5,15,80,150,150,9)==0


@pytest.mark.asyncio
async def test_heart_stops_and_history(tmp_path,monkeypatch):
    monkeypatch.setenv("BOBOBEI_DESKTOP_DATA_DIR",str(tmp_path))
    s=DesktopStudio(Settings(mode="simulate",open_browser=False))
    async with TestClient(TestServer(s.app)) as client:
        headers={"X-Access-Token":s.owner_token}
        async def post(action, status=200, **values):
            res=await client.post("/api/desktop/heart/"+action,headers=headers,json=values)
            assert res.status==status, await res.text()
            return await res.json()
        assert (await client.get("/api/desktop/records")).status==401
        await post("start",409,config=DEFAULT)
        await post("demo",bpm=80)
        await post("start",400,config=DEFAULT[:-1]+[181])
        await post("start",config=[5,15,5,15,3,5,60,150])
        await asyncio.sleep(.18)
        assert s.engine.levels==dict(suction=5,vibration=5,electric=0)
        assert (await client.post("/api/desktop/output",headers=headers,json={"electric":25})).status==409
        await post("demo",bpm=150)
        await post("demo",bpm=80)
        await asyncio.sleep(.1)
        assert not any(s.engine.levels.values())
        assert "阈值" in s.reason
        await post("start",config=DEFAULT)
        s.last-=4
        await asyncio.sleep(.15)
        assert not any(s.engine.levels.values())
        assert "中断" in s.reason
        await post("demo",bpm=80)
        await post("start",config=DEFAULT)
        await asyncio.sleep(3.3)
        assert not any(s.engine.levels.values())
        assert s.desktop_mode is None
        assert len(s.records)==3
        await client.post("/api/desktop/start",headers=headers,json={"mode":"snake"})
        await client.post("/api/desktop/stop",headers=headers,json={"mode":"snake","result":"长度 5"})
        assert s.records[0]["outcome"]=="长度 5"
        assert len(s.records)==4
        assert (await client.delete("/api/desktop/records",headers=headers)).status==200
        assert not s.records
        assert (tmp_path/"play_records.json").read_text()=="[]"
