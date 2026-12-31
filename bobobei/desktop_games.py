"""桌面版小游戏配置：与 Android 端 GameConfig / SnakeConfig / Match3Config / FlapConfig / JumpConfig 对齐。

配置保存在本机 %LOCALAPPDATA%\\BoboBeiDesktop\\game_configs.json（可用环境变量 BOBOBEI_DESKTOP_DATA_DIR 覆盖目录）。
"""
from __future__ import annotations

import json
import os
from pathlib import Path
from typing import Any

GAMES = ("mole", "snake", "match3", "flap", "jump")

DEFAULTS: dict[str, dict[str, Any]] = {
    # 打地鼠：对应 Android GameConfig
    "mole": {"maxSuction": 40, "maxVibration": 40, "maxElectric": 0, "penaltyPercent": 100, "penaltySeconds": 30},
    # 以下四款对应 Android 的参考标定默认值
    "snake": {"dSuction": 20, "pSuction": 45, "dVibration": 30, "pVibration": 70, "cElectric": 0, "electricEnabled": False, "penaltySeconds": 10},
    "match3": {"dSuction": 20, "pSuction": 45, "dVibration": 30, "pVibration": 70, "cElectric": 0, "electricEnabled": False, "inventoryBonus": False, "caramelMode": False},
    "flap": {"dSuction": 20, "pSuction": 45, "dVibration": 30, "pVibration": 70, "cElectric": 0, "electricEnabled": False, "mode": "standard", "burstSeconds": 10},
    "jump": {"dSuction": 20, "pSuction": 45, "dVibration": 30, "pVibration": 70, "cElectric": 0, "electricEnabled": False, "mode": "standard", "baseT": 4, "burstSeconds": 10, "dwellWave": False, "chargeTick": False},
}


def _int(value: Any, default: int, lo: int, hi: int) -> int:
    try:
        n = int(round(float(value)))
    except (TypeError, ValueError):
        n = default
    return max(lo, min(hi, n))


def _bool(value: Any, default: bool = False) -> bool:
    if isinstance(value, bool):
        return value
    if isinstance(value, (int, float)):
        return bool(value)
    if isinstance(value, str):
        return value.strip().lower() in ("1", "true", "on", "yes")
    return default


def normalize(game: str, raw: dict[str, Any] | None) -> dict[str, Any]:
    """按 Android 端规则归一化：D ≤ P ≤ 100；电击 0..100（打地鼠 0..15）；开关强制布尔。"""
    raw = raw if isinstance(raw, dict) else {}
    d = DEFAULTS[game]
    if game == "mole":
        return {
            "maxSuction": _int(raw.get("maxSuction"), d["maxSuction"], 0, 100),
            "maxVibration": _int(raw.get("maxVibration"), d["maxVibration"], 0, 100),
            "maxElectric": _int(raw.get("maxElectric"), d["maxElectric"], 0, 15),
            "penaltyPercent": _int(raw.get("penaltyPercent"), d["penaltyPercent"], 0, 100),
            "penaltySeconds": _int(raw.get("penaltySeconds"), d["penaltySeconds"], 5, 120),
        }
    ds = _int(raw.get("dSuction"), d["dSuction"], 1, 100)
    ps = _int(raw.get("pSuction"), d["pSuction"], 1, 100)
    ps = max(ds, min(100, ps))
    dv = _int(raw.get("dVibration"), d["dVibration"], 1, 100)
    pv = _int(raw.get("pVibration"), d["pVibration"], 1, 100)
    pv = max(dv, min(100, pv))
    out: dict[str, Any] = {
        "dSuction": ds, "pSuction": ps,
        "dVibration": dv, "pVibration": pv,
        "cElectric": _int(raw.get("cElectric"), d["cElectric"], 0, 100),
        "electricEnabled": _bool(raw.get("electricEnabled"), d.get("electricEnabled", False)),
    }
    if game == "snake":
        out["penaltySeconds"] = _int(raw.get("penaltySeconds"), d["penaltySeconds"], 1, 120)
    elif game == "match3":
        out["inventoryBonus"] = _bool(raw.get("inventoryBonus"), d.get("inventoryBonus", False))
        out["caramelMode"] = _bool(raw.get("caramelMode"), d.get("caramelMode", False))
    elif game == "flap":
        out["mode"] = "hardcore" if str(raw.get("mode", d["mode"])) == "hardcore" else "standard"
        out["burstSeconds"] = _int(raw.get("burstSeconds"), d["burstSeconds"], 1, 120)
    elif game == "jump":
        out["mode"] = "hardcore" if str(raw.get("mode", d["mode"])) == "hardcore" else "standard"
        out["baseT"] = _int(raw.get("baseT"), d["baseT"], 1, 120)
        out["burstSeconds"] = _int(raw.get("burstSeconds"), d["burstSeconds"], 1, 120)
        out["dwellWave"] = _bool(raw.get("dwellWave"), d.get("dwellWave", False))
        out["chargeTick"] = _bool(raw.get("chargeTick"), d.get("chargeTick", False))
    return out


def data_dir() -> Path:
    override = os.environ.get("BOBOBEI_DESKTOP_DATA_DIR")
    if override:
        return Path(override)
    base = os.environ.get("LOCALAPPDATA") or str(Path.home())
    return Path(base) / "BoboBeiDesktop"


class GameConfigStore:
    def __init__(self) -> None:
        self.path = data_dir() / "game_configs.json"
        self.configs: dict[str, dict[str, Any]] = {g: dict(v) for g, v in DEFAULTS.items()}
        self.load()

    def load(self) -> None:
        try:
            if self.path.exists():
                raw = json.loads(self.path.read_text(encoding="utf-8"))
                if isinstance(raw, dict):
                    for g in GAMES:
                        if g in raw:
                            self.configs[g] = normalize(g, raw[g])
        except Exception:
            # 配置损坏时回退默认值，不影响启动
            self.configs = {g: dict(v) for g, v in DEFAULTS.items()}

    def save(self) -> None:
        try:
            self.path.parent.mkdir(parents=True, exist_ok=True)
            self.path.write_text(json.dumps(self.configs, ensure_ascii=False, indent=2), encoding="utf-8")
        except Exception:
            pass

    def get(self, game: str) -> dict[str, Any]:
        game = game if game in self.configs else "mole"
        return dict(self.configs[game])

    def all(self) -> dict[str, dict[str, Any]]:
        return {g: dict(self.configs[g]) for g in GAMES}

    def update(self, game: str, raw: dict[str, Any] | None, reset: bool = False) -> dict[str, Any]:
        if game not in DEFAULTS:
            raise ValueError(f"未知小游戏：{game}")
        cfg = normalize(game, dict(DEFAULTS[game]) if reset else raw)
        self.configs[game] = cfg
        self.save()
        return dict(cfg)
