"""Windows 桌面版自更新：检查 GitHub Releases → 下载新 EXE → SHA-256 校验 → 退出后替换并重启。

- 更新源默认 https://api.github.com/repos/epiphanyovo-1/bobobei-console/releases/latest
  （可用环境变量 BOBOBEI_UPDATE_API 指向镜像/本地测试服务）。
- 桌面版资产约定：Release 中文件名包含 BoboBei-Console-Desktop 的 .exe；版本号优先取文件名里的 x.y.z，
  没有则回退 tag_name（去掉前缀 v）。例如 BoboBei-Console-Desktop-v1.2.02.exe。
- 只接受带 sha256 digest 的资产；校验失败不落盘为可安装文件。
"""
from __future__ import annotations

import asyncio
import hashlib
import json
import logging
import os
import re
import subprocess
import sys
import time
from pathlib import Path
from typing import Any

import aiohttp

from .desktop_games import data_dir

log = logging.getLogger("bobobei.desktop.update")

DEFAULT_API = "https://api.github.com/repos/epiphanyovo-1/bobobei-console/releases/latest"
ASSET_VERSION_RE = re.compile(r"(\d+(?:\.\d+){1,3})")


def parse_version(v: str) -> list[int]:
    parts = re.findall(r"\d+", str(v or "").removeprefix("v").split("-")[0])
    return [int(x) for x in parts] if parts else [0]


def is_newer(latest: str, current: str) -> bool:
    a, b = parse_version(latest), parse_version(current)
    for i in range(max(len(a), len(b))):
        x = a[i] if i < len(a) else 0
        y = b[i] if i < len(b) else 0
        if x != y:
            return x > y
    # 数值相同但写法不同（例如 1.2.1 与 1.2.01）：按原始分段字典序兜底
    ra = str(latest).removeprefix("v").split(".")
    rb = str(current).removeprefix("v").split(".")
    if len(ra) == len(rb):
        for x, y in zip(ra, rb):
            if x != y:
                return x > y
    return False


class DesktopUpdateManager:
    def __init__(self, current_version: str | None = None) -> None:
        self.current_version = current_version or os.environ.get("BOBOBEI_DESKTOP_VERSION") or "1.2.01"
        self.info: dict[str, Any] | None = None
        self.status: dict[str, Any] = {
            "state": "idle",  # idle / downloading / ready / error / applying
            "progress": 0,
            "message": "",
            "file": None,
            "sha256": None,
        }
        self._task: asyncio.Task[Any] | None = None
        self._lock = asyncio.Lock()

    async def check(self) -> dict[str, Any]:
        api_url = os.environ.get("BOBOBEI_UPDATE_API", DEFAULT_API)
        headers = {
            "Accept": "application/vnd.github+json",
            "User-Agent": f"BoboBeiConsoleDesktop/{self.current_version}",
            "X-GitHub-Api-Version": "2022-11-28",
        }
        timeout = aiohttp.ClientTimeout(total=25, connect=10)
        async with aiohttp.ClientSession(headers=headers, timeout=timeout) as session:
            async with session.get(api_url) as resp:
                if resp.status != 200:
                    raise RuntimeError(f"检查更新失败：HTTP {resp.status}")
                raw = await resp.read()
        root = json.loads(raw.decode("utf-8"))
        if root.get("draft") or root.get("prerelease"):
            raise RuntimeError("检查更新失败：未找到正式 Release")
        tag = str(root.get("tag_name") or "").removeprefix("v")
        assets = root.get("assets") or []
        chosen: dict[str, Any] | None = None
        for a in assets:
            name = str(a.get("name") or "")
            low = name.lower()
            if low.endswith(".exe") and "bobobei-console-desktop" in low:
                chosen = a
                break
        version = tag or "0"
        result: dict[str, Any] = {
            "current": self.current_version,
            "tag": tag,
            "has_update": False,
            "latest": None,
            "notes": str(root.get("body") or ""),
            "asset": None,
            "message": "",
        }
        if not chosen:
            result["message"] = f"未找到桌面版安装包资产（当前 Release：{tag or '未知'}）。当前版本 v{self.current_version}。"
            self.info = result
            return result
        name = str(chosen.get("name") or "")
        m = ASSET_VERSION_RE.search(name)
        version = m.group(1) if m else (tag or "0")
        digest = str(chosen.get("digest") or "")
        sha = digest[7:].lower() if digest.lower().startswith("sha256:") else (digest.lower() if len(digest) == 64 else None)
        asset = {
            "name": name,
            "size": int(chosen.get("size") or 0),
            "url": str(chosen.get("browser_download_url") or ""),
            "sha256": sha,
        }
        result["latest"] = version
        result["asset"] = asset
        if is_newer(version, self.current_version):
            result["has_update"] = True
            result["message"] = f"发现新版本 v{version}"
        else:
            result["message"] = f"当前已是最新版本 v{self.current_version}"
        self.info = result
        return result

    async def start_download(self) -> dict[str, Any]:
        async with self._lock:
            if not self.info or not self.info.get("has_update") or not self.info.get("asset"):
                raise RuntimeError("没有可用的新版本，请先检查更新")
            if self.status.get("state") == "downloading":
                return dict(self.status)
            if self.status.get("state") == "applying":
                raise RuntimeError("正在应用更新")
            asset = self.info["asset"]
            if not asset.get("url") or not asset.get("sha256"):
                raise RuntimeError("更新资产缺少下载地址或 SHA-256 摘要，已拒绝下载")
            self.status = {"state": "downloading", "progress": 0, "message": "正在下载更新包…", "file": None, "sha256": None}
            self._task = asyncio.create_task(self._download_task(self.info))
            return dict(self.status)

    async def _download_task(self, info: dict[str, Any]) -> None:
        asset = info["asset"]
        updates_dir = data_dir() / "updates"
        updates_dir.mkdir(parents=True, exist_ok=True)
        target = updates_dir / "BoboBei-Console-Desktop-update.exe"
        part = updates_dir / "BoboBei-Console-Desktop-update.part"
        try:
            for f in (target, part):
                if f.exists():
                    f.unlink()
            timeout = aiohttp.ClientTimeout(total=600, connect=20, sock_read=120)
            digest = hashlib.sha256()
            done = 0
            total = int(asset.get("size") or 0)
            headers = {"User-Agent": f"BoboBeiConsoleDesktop/{self.current_version}"}
            async with aiohttp.ClientSession(timeout=timeout, headers=headers) as session:
                async with session.get(asset["url"]) as resp:
                    if resp.status != 200:
                        raise RuntimeError(f"下载失败：HTTP {resp.status}")
                    if not total:
                        total = int(resp.headers.get("Content-Length") or 0)
                    with open(part, "wb") as out:
                        async for chunk in resp.content.iter_chunked(128 * 1024):
                            if not chunk:
                                continue
                            out.write(chunk)
                            digest.update(chunk)
                            done += len(chunk)
                            if total > 0:
                                self.status["progress"] = min(99, int(done * 100 / total))
                            self.status["message"] = f"正在下载更新包… {done / 1024 / 1024:.1f} MB" + (f" / {total / 1024 / 1024:.1f} MB" if total else "")
            actual = digest.hexdigest()
            if actual.lower() != str(asset["sha256"]).lower():
                try:
                    part.unlink()
                except OSError:
                    pass
                raise RuntimeError("更新包 SHA-256 校验失败，已删除下载文件")
            os.replace(part, target)
            self.status.update({"state": "ready", "progress": 100, "message": "下载完成，SHA-256 校验通过，可安装并重启。", "file": str(target), "sha256": actual})
        except Exception as exc:  # noqa: BLE001
            try:
                if part.exists():
                    part.unlink()
            except OSError:
                pass
            self.status.update({"state": "error", "message": str(exc) or "下载更新失败"})
            log.warning("桌面更新下载失败：%s", exc)

    def get_status(self) -> dict[str, Any]:
        data = dict(self.status)
        if data.get("file"):
            # 不回传完整本地路径以外的信息；前端仅需要状态
            data["fileReady"] = True
            data.pop("file", None)
        return data

    def apply(self) -> str:
        if self.status.get("state") != "ready":
            raise RuntimeError("更新包尚未下载完成或校验未通过")
        file = Path(str(self.status.get("file") or ""))
        if not file.exists():
            raise RuntimeError("更新包文件不存在，请重新下载")
        if not getattr(sys, "frozen", False):
            raise RuntimeError("当前是源码运行模式，无法自动替换；请运行打包后的 EXE 再试，或手动替换 exe")
        target = Path(sys.executable)
        args = " ".join(subprocess.list2cmdline([a]) for a in sys.argv[1:])
        # 用 .cmd 批处理做更新助手：cmd.exe 启动极快（远快于 PowerShell），可在本进程退出前进入等待，
        # 等待约 2 秒后循环尝试覆盖（目标进程退出会释放 EXE），成功后以原参数重启。
        helper = file.parent / "update-helper.cmd"
        script = "\r\n".join([
            "@echo off",
            "setlocal EnableExtensions",
            "set \"LOG=%BB_UPDATE_SRC%\"",
            "for %%I in (\"%LOG%\") do set \"LOGPATH=%%~dpIupdate-helper.log\"",
            "echo start > \"%LOGPATH%\" 2>nul",
            "ping -n 5 127.0.0.1 >nul",
            "set /a k=0",
            ":trycopy",
            "copy /Y /B \"%BB_UPDATE_SRC%\" \"%BB_UPDATE_DST%\" >nul 2>&1",
            "if not errorlevel 1 goto start",
            "set /a k+=1",
            "if %k% GEQ 120 goto failed",
            "ping -n 2 127.0.0.1 >nul",
            "goto trycopy",
            ":start",
            "echo copied >> \"%LOGPATH%\" 2>nul",
            "if \"%BB_UPDATE_ARGS%\"==\"\" (start \"\" \"%BB_UPDATE_DST%\") else (start \"\" \"%BB_UPDATE_DST%\" %BB_UPDATE_ARGS%)",
            "echo started >> \"%LOGPATH%\" 2>nul",
            "exit /b 0",
            ":failed",
            "echo copy-failed >> \"%LOGPATH%\" 2>nul",
            "exit /b 1",
            "",
        ])
        helper.write_text(script, encoding="ascii", errors="ignore")
        env = os.environ.copy()
        # PyInstaller 单文件模式会给自己设置 _MEIPASS2 / _PYI_* 等内部变量；更新助手重启新 EXE 前必须清理，
        # 否则新进程会误用已经删除的旧解压目录，启动时报错。
        for key in list(env.keys()):
            if key.upper().startswith("_PYI") or key.upper().startswith("_MEIPASS"):
                env.pop(key, None)
        env["BB_UPDATE_PID"] = str(os.getpid())
        env["BB_UPDATE_SRC"] = str(file)
        env["BB_UPDATE_DST"] = str(target)
        env["BB_UPDATE_ARGS"] = args
        creationflags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        subprocess.Popen(
            ["cmd.exe", "/d", "/c", str(helper)],
            env=env,
            creationflags=creationflags,
            close_fds=True,
        )
        self.status.update({"state": "applying", "message": "正在应用更新：程序将退出，替换完成后自动重启。"})
        log.info("已启动更新助手：target=%s src=%s", target, file)
        return "正在应用更新，程序即将退出并自动重启"
