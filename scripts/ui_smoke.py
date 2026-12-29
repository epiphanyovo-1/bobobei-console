#!/usr/bin/env python3
"""可选的真浏览器冒烟验证（需要: pip install playwright，以及本机 Chrome）。

    python scripts/ui_smoke.py

它会自启一个 simulate 模式的服务器，用无头 Chrome 打开页面：
手动滑杆 → 全部停止 → 演示节拍声控（含电流脉冲）→ 生成远程邀请 → 访客端手动与声控 → 主人停止。
截图落在 screenshots/（已 gitignore）。仅用于开发自测，不触碰真实蓝牙设备。
"""
from __future__ import annotations

import json
import os
import subprocess
import sys
import time
import urllib.request
from pathlib import Path

from playwright.sync_api import sync_playwright

ROOT = Path(__file__).resolve().parents[1]
PORT = int(os.environ.get("SMOKE_PORT", "8791"))
TOKEN = os.environ.get("SMOKE_TOKEN", "smoke-owner-token")
BASE = f"http://127.0.0.1:{PORT}"
SHOTS = ROOT / "screenshots"
ZEROS = {"suction": 0, "vibration": 0, "electric": 0}


def api(path: str, token: str = TOKEN, method: str = "GET", body: dict | None = None) -> dict:
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(
        BASE + path,
        data=data,
        method=method,
        headers={"Authorization": f"Bearer {token}", "Content-Type": "application/json"},
    )
    with urllib.request.urlopen(req, timeout=5) as res:
        return json.loads(res.read())


def wait_for(pred, timeout=10.0, interval=0.05, label="condition"):
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        try:
            last = pred()
            if last:
                return last
        except Exception as exc:  # noqa: BLE001
            last = exc
        time.sleep(interval)
    raise AssertionError(f"timeout waiting for {label}; last={last!r}")


def fire_range(page, element_id: str, value: int):
    page.evaluate(
        """([id, value]) => {
            const r = document.getElementById(id);
            r.value = String(value);
            r.dispatchEvent(new Event('input', { bubbles: true }));
            r.dispatchEvent(new Event('change', { bubbles: true }));
        }""",
        [element_id, value],
    )


def main() -> int:
    SHOTS.mkdir(exist_ok=True)
    env = os.environ.copy()
    env["PYTHONIOENCODING"] = "utf-8"
    proc = subprocess.Popen(
        [sys.executable, "run.py", "--mode", "simulate", "--port", str(PORT), "--token", TOKEN,
         "--keepalive", "3600", "--log-level", "WARNING"],
        cwd=str(ROOT), env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
    )
    errors: list[str] = []
    results: dict = {}
    try:
        wait_for(lambda: api("/api/state")["ok"], timeout=15, label="server up")
        with sync_playwright() as p:
            browser = p.chromium.launch(
                channel="chrome", headless=True,
                args=["--autoplay-policy=no-user-gesture-required", "--mute-audio"],
            )
            owner_ctx = browser.new_context(viewport={"width": 390, "height": 844}, device_scale_factor=2, locale="zh-CN")
            page = owner_ctx.new_page()
            page.on("pageerror", lambda e: errors.append(f"owner pageerror: {e}"))
            page.on("console", lambda m: errors.append(f"owner console.{m.type}: {m.text}") if m.type == "error" else None)

            page.goto(f"{BASE}/?token={TOKEN}", wait_until="domcontentloaded")
            page.wait_for_selector("#main-view:not(.hidden)", timeout=10000)
            page.wait_for_function("document.querySelector('#ws-text').textContent === '已连接'", timeout=5000)
            page.wait_for_timeout(300)
            page.screenshot(path=str(SHOTS / "01-owner-mobile-idle.png"), full_page=True)
            results["role"] = page.text_content("#badge-role")
            results["device"] = page.text_content("#device-badge-text")

            # ---- 手动滑杆 + 全部停止 ----
            fire_range(page, "range-suction", 55)
            wait_for(lambda: api("/api/state")["state"]["levels"]["suction"] == 55, label="manual suction=55")
            page.wait_for_function("document.querySelector('#val-suction').textContent === '55'", timeout=3000)
            results["manual_suction"] = api("/api/state")["state"]["levels"]["suction"]
            page.click("#btn-stop")
            wait_for(lambda: api("/api/state")["state"]["levels"] == ZEROS, label="stop all zero")

            # ---- 演示节拍声控：启用电流，检查三路输出 ----
            page.locator("#audio-settings summary").click()
            page.check("#ae-electric")
            page.locator("#btn-audio-start").scroll_into_view_if_needed()
            page.click("#btn-audio-start")
            page.wait_for_function("document.querySelector('#audio-pill').textContent === '声控中'", timeout=8000)
            samples = []
            for _ in range(70):
                st = api("/api/state")["state"]
                samples.append(st["levels"])
                time.sleep(0.08)
            peak = {m: max(s[m] for s in samples) for m in ZEROS}
            results["audio_peak"] = peak
            results["audio_frames_nonzero"] = {
                m: sum(1 for s in samples if s[m] > 0) for m in ZEROS
            }
            results["audio_lease_by"] = api("/api/state")["state"]["audio"]["by"]
            page.screenshot(path=str(SHOTS / "02-owner-audio-running-mobile.png"), full_page=True)
            assert peak["suction"] > 0, f"suction never rose: {peak}"
            assert peak["vibration"] > 0, f"vibration never rose: {peak}"
            assert peak["electric"] > 0, f"electric pulse never detected: {peak}"

            page.click("#btn-audio-stop")
            wait_for(lambda: api("/api/state")["state"]["levels"] == ZEROS and not api("/api/state")["state"]["audio"]["active"], label="audio stop zero")
            results["after_audio_stop"] = api("/api/state")["state"]["levels"]

            # ---- 远程邀请 + 访客 ----
            page.locator("#btn-invite").scroll_into_view_if_needed()
            page.click("#btn-invite")
            page.wait_for_selector("#invite-result:not(.hidden)", timeout=5000)
            invite_link = page.input_value("#invite-link")
            results["invite_link_ok"] = invite_link.startswith(BASE + "/?token=")
            page.screenshot(path=str(SHOTS / "03-owner-invite-mobile.png"), full_page=True)

            guest_ctx = browser.new_context(viewport={"width": 390, "height": 844}, device_scale_factor=2, locale="zh-CN")
            gp = guest_ctx.new_page()
            gp.on("pageerror", lambda e: errors.append(f"guest pageerror: {e}"))
            gp.on("console", lambda m: errors.append(f"guest console.{m.type}: {m.text}") if m.type == "error" else None)
            gp.goto(invite_link, wait_until="domcontentloaded")
            gp.wait_for_selector("#main-view:not(.hidden)", timeout=10000)
            gp.wait_for_function("document.querySelector('#ws-text').textContent === '已连接'", timeout=5000)
            gp.wait_for_timeout(300)
            results["guest_role_badge"] = gp.text_content("#badge-role")
            results["guest_owner_card_visible"] = gp.is_visible("#device-card")
            assert results["guest_role_badge"] == "访客"
            assert results["guest_owner_card_visible"] is False
            gp.screenshot(path=str(SHOTS / "04-guest-mobile-idle.png"), full_page=True)

            fire_range(gp, "range-vibration", 35)
            wait_for(lambda: api("/api/state")["state"]["levels"]["vibration"] == 35, label="guest manual vibration=35")
            page.wait_for_function("document.querySelector('#val-vibration').textContent === '35'", timeout=3000)
            results["guest_manual_synced_to_owner"] = page.text_content("#val-vibration")

            # 访客主持声控（用自己的手机分析演示音频）
            gp.locator("#audio-settings summary").click()
            gp.check("#ae-electric")
            gp.locator("#btn-audio-start").scroll_into_view_if_needed()
            gp.click("#btn-audio-start")
            gp.wait_for_function("document.querySelector('#audio-pill').textContent === '声控中'", timeout=8000)
            gsamples = []
            for _ in range(50):
                st = api("/api/state")["state"]
                gsamples.append(st["levels"])
                time.sleep(0.08)
            gpeak = {m: max(s[m] for s in gsamples) for m in ZEROS}
            results["guest_audio_peak"] = gpeak
            results["guest_audio_by"] = api("/api/state")["state"]["audio"]["by"]
            assert gpeak["suction"] > 0 and gpeak["vibration"] > 0, gpeak
            assert results["guest_audio_by"] == "访客"
            gp.screenshot(path=str(SHOTS / "05-guest-audio-running-mobile.png"), full_page=True)
            # 主人端看到远程声控提示与锁定
            page.wait_for_function("document.querySelector('#audio-pill').textContent.includes('访客')", timeout=4000)
            page.wait_for_timeout(200)
            page.screenshot(path=str(SHOTS / "06-owner-viewing-guest-audio-mobile.png"), full_page=True)
            results["owner_sees_guest_audio_pill"] = page.text_content("#audio-pill")
            results["owner_manual_locked_note"] = page.text_content("#manual-lock-text")

            # 主人远程停止访客的声控
            page.locator("#btn-audio-stop").click()
            wait_for(lambda: api("/api/state")["state"]["levels"] == ZEROS and not api("/api/state")["state"]["audio"]["active"], label="owner stops guest audio")
            gp.wait_for_function("document.querySelector('#audio-pill').textContent === '未开启'", timeout=5000)
            page.wait_for_function("document.querySelector('#audio-pill').textContent === '未开启'", timeout=5000)
            results["guest_after_remote_stop"] = gp.text_content("#audio-pill")

            # ---- 桌面端宽屏截图（主人）----
            desk_ctx = browser.new_context(viewport={"width": 1440, "height": 980}, device_scale_factor=1, locale="zh-CN")
            dp = desk_ctx.new_page()
            dp.on("pageerror", lambda e: errors.append(f"desktop pageerror: {e}"))
            dp.goto(f"{BASE}/?token={TOKEN}", wait_until="domcontentloaded")
            dp.wait_for_selector("#main-view:not(.hidden)", timeout=10000)
            dp.wait_for_function("document.querySelector('#ws-text').textContent === '已连接'", timeout=5000)
            dp.wait_for_timeout(400)
            dp.screenshot(path=str(SHOTS / "07-owner-desktop-idle.png"), full_page=True)
            # 宽屏下开启声控截图
            dp.locator("#btn-audio-start").click()
            dp.wait_for_function("document.querySelector('#audio-pill').textContent === '声控中'", timeout=8000)
            dp.wait_for_timeout(2200)
            dp.screenshot(path=str(SHOTS / "08-owner-desktop-audio-running.png"), full_page=True)
            dp.click("#btn-stop")
            wait_for(lambda: api("/api/state")["state"]["levels"] == ZEROS, label="desktop stop")
            desk_ctx.close()
            guest_ctx.close()
            owner_ctx.close()
            browser.close()
        results["errors"] = errors
        print(json.dumps(results, ensure_ascii=False, indent=2))
        if errors:
            print("BROWSER ERRORS PRESENT", file=sys.stderr)
            return 2
        return 0
    finally:
        proc.terminate()
        try:
            out, _ = proc.communicate(timeout=8)
        except subprocess.TimeoutExpired:
            proc.kill()
            out, _ = proc.communicate()
        if out:
            text = out.decode("utf-8", "replace")
            if "Traceback" in text or "ERROR" in text:
                print("---- server output ----", file=sys.stderr)
                print(text[-3000:], file=sys.stderr)


if __name__ == "__main__":
    raise SystemExit(main())
