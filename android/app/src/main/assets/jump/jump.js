/*
 * 跳一跳：蓄力（规则书 v1 · 啵啵贝 Pro 适配版）
 * -----------------------------------------------------------------------------
 * 玩法与蓄力物理参考 tycofficial/tiaoyitiao（https://github.com/tycofficial/tiaoyitiao，
 * commit 16a52c13d045cbf5415954d0a3986c0427bcb9b8）所整理的历史跳一跳逻辑：
 * 上游 constants 重力 720、BOTTLE.velocityY=135+15*hold、velocityYIncrement=15、
 * velocityZIncrement=70（velocityZ 上限 150）、BLOCK.radius=5 / maxDistance=17、
 * 完美中心距离判定与特殊平台 2 秒彩蛋思路。本文件是全新的 Canvas-2D 实现，
 * 不包含上游 index.html 的 Three.js、字体、图片、音频或商城/排行/皮肤/无敌模式代码；
 * 上游来源与第三方权利提示见 UPSTREAM.txt 与 THIRD_PARTY_NOTICES-upstream.md。
 *
 * 本规则书要求（相对上游）：
 *  - 按住蓄力，松开起跳；满蓄 q=1 后继续按住满 2.0 秒强制自动脱手（q=1）。
 *  - 腾空底噪 15%×D吸；普通落地 1.2s/80%；完美 1.5+0.2×(c−1) 秒、封顶 2.5s、100%。
 *  - 标准版可站立收手（收官浪+余韵）；标准/硬核摔落爆表；标准 N=0 冷启动豁免。
 *  - 标准 N≥1：T=min(15,T基+N)；硬核固定 T爆；250ms 落雷、2Hz 重击、可选电流窗口。
 *  - 可选：特殊平台逗留浪（站满 2s）与蓄力滴答（每 0.25s 轻点），默认均关闭。
 *
 * 实现约定（规则书未逐项指定处，详见 android/README.md）：
 *  - q=clamp(T_hold/2.5s,0,1)；用上游速度关系做归一化后映射到 2D：
 *      vy = 980 + 120q (px/s)，g = 4100 px/s²，vx = 560q px/s，
 *      飞行时长 T=2vy/g，跳距=vx·T（q=1 约 300.5px）。
 *  - 普通落地/完美/收手/逗留浪的“缓升→峰值平台→缓落”取 20%/55%/25% 形状；
 *    收手浪从当前值升至峰值再落到 15%×D吸，随后 4s 余韵渐隐；落地浪落到新 N 的立足底噪。
 *  - 立足底噪呼吸：约4s 周期，围绕 B(N) ±3%×D吸（正弦），N=0 恒 0。
 *  - 日常吮吸按 250ms 采样（起飞后 0.15s 降底噪段逐帧输出）；爆表按帧计算。
 *  - 特殊平台逗留浪：固定 2.0s、100%×D吸，三连点 150ms/间隔100ms/60%×D震；
 *    只在站立稳定后计时；提前蓄力取消本次逗留，每块平台只触发一次；
 *    逗留浪进行中开始蓄力会取消该浪并进入蓄力（已触发标记保留，不重复）。
 *  - 蓄力滴答：蓄力起点后每 250ms 一记 80ms 轻点，强度 (20+30q)%×D震；
 *    过载满蓄期间保持 50%，直到自动脱手；松开后不补发。
 *  - 震动脉冲按幅度求和后截断 D震；爆表阶段单独用 2Hz 节拍。
 *  - 可选本地最高 N 记录未实现（规则书可选项）。
 */
(function () {
  'use strict';

  var bridge = window.AndroidGame || null;
  var W = 400, H = 600;
  var TOP_Y = 430;
  var VY_BASE = 980, VY_INC = 120, GRAV = 4100, VX_MAX = 560;
  var T_MAX_MS = 2500, OVERLOAD_AFTER_FULL_MS = 2000, AUTO_RELEASE_AT_MS = 4500;
  var SUCTION_STEP_MS = 250;
  var AIR_BASE_PCT = 15;
  var AIR_DROP_MS = 150;
  var AFTERGLOW_MS = 4000;
  var PERFECT_ZONE = 9;
  var PAWN_FOOT_HALF = 10;
  var NEXT_DIST_MIN = 112, NEXT_DIST_MAX = 272;
  var PLATFORM_W_MIN = 64, PLATFORM_W_MAX = 88;
  var LANDING_NORMAL_MS = 1200;
  var PERFECT_BASE_MS = 1500, PERFECT_STEP_MS = 200, PERFECT_CAP_MS = 2500;
  var DWELL_DELAY_MS = 2000, DWELL_WAVE_MS = 2000;
  var BURST_RAMP_MS = 250;
  var BURST_FALL_CAP = 15;

  var DEFAULT_CFG = {
    dSuction: 20, pSuction: 45, dVibration: 30, pVibration: 70,
    cElectric: 0, electricEnabled: false, mode: 'standard',
    baseT: 4, burstSeconds: 10, dwellWave: false, chargeTick: false
  };
  var cfg = normalizeCfg(DEFAULT_CFG);
  var PLATFORM_COLORS = ['#5673d9', '#e69b4c', '#d56888', '#49a892', '#8d73cf', '#c9a447', '#3f9bc3'];

  var $ = function (id) { return document.getElementById(id); };
  var canvas = $('jumpCanvas');
  var ctx = canvas.getContext('2d');
  var stageEl = $('jumpStage'), shellEl = $('jumpShell');
  var overlayEl = $('jumpOverlay'), ovTitleEl = $('jumpOvTitle'), ovSubEl = $('jumpOvSub');
  var nEl = $('jumpN'), cEl = $('jumpC'), qEl = $('jumpQ'), outEl = $('jumpOut');
  var badgeEl = $('jumpModeBadge'), cfgSummaryEl = $('jumpCfg'), statusEl = $('jumpStatus');
  var btnHold = $('btnJumpHold'), btnClose = $('btnJumpClose'), btnEmergency = $('btnJumpEmergency');

  var manualMode = !!window.__jumpManual;
  var testClock = 0;
  var nativeReady = !bridge;
  var readyHint = '';
  var lastFrameReal = 0;
  var sessionStarted = false;

  var state = 'idle'; // idle | charging | flying | landing | closing | bursting | result
  var N = 0, perfectStreak = 0;
  var platforms = [], current = null, next = null;
  var camX = 0, camTargetX = 0;
  var pawn = { x: 0, rot: 0, squash: 1 };
  var charge = null, flight = null, landing = null, dwell = null, closing = null, burst = null, result = null;
  var vibPulses = [];
  var out = { s: 0, v: 0, e: 0 }, lastSent = { s: 0, v: 0, e: 0 }, lastSentReal = -1e12;
  var nextSuctionStepAt = 0, nextChargeTickAt = 0;
  var standSince = 0;
  var ambientTime = 0, floaters = [], ripples = [];
  var activePointer = null, activeKey = false, suppressSpace = false;

  function nowMs() { return manualMode ? testClock : performance.now(); }
  function clamp(x, lo, hi) { if (!isFinite(x)) return lo; return Math.min(hi, Math.max(lo, x)); }
  function smooth(x) { x = clamp(x, 0, 1); return x * x * (3 - 2 * x); }
  function secText(x) { return Number(x).toFixed(1); }
  function ceilSec(ms) { return Math.max(0, Math.ceil(ms / 1000)); }

  function normalizeCfg(raw) {
    raw = raw || {};
    var ds = Math.round(clamp(parseFloat(raw.dSuction), 1, 100)); if (!isFinite(ds)) ds = 20;
    var ps = Math.round(clamp(parseFloat(raw.pSuction), ds, 100)); if (!isFinite(ps)) ps = Math.max(ds, 45);
    var dv = Math.round(clamp(parseFloat(raw.dVibration), 1, 100)); if (!isFinite(dv)) dv = 30;
    var pv = Math.round(clamp(parseFloat(raw.pVibration), dv, 100)); if (!isFinite(pv)) pv = Math.max(dv, 70);
    var ce = Math.round(clamp(parseFloat(raw.cElectric), 0, 100)); if (!isFinite(ce)) ce = 0;
    var bt = Math.round(clamp(parseFloat(raw.baseT), 1, 120)); if (!isFinite(bt)) bt = 4;
    var bs = Math.round(clamp(parseFloat(raw.burstSeconds), 1, 120)); if (!isFinite(bs)) bs = 10;
    return {
      dSuction: ds, pSuction: ps, dVibration: dv, pVibration: pv, cElectric: ce,
      electricEnabled: !!raw.electricEnabled,
      mode: raw.mode === 'hardcore' ? 'hardcore' : 'standard',
      baseT: bt, burstSeconds: bs,
      dwellWave: !!raw.dwellWave, chargeTick: !!raw.chargeTick
    };
  }
  function cfgPublic() {
    return {
      dSuction: cfg.dSuction, pSuction: cfg.pSuction, dVibration: cfg.dVibration, pVibration: cfg.pVibration,
      cElectric: cfg.cElectric, electricEnabled: cfg.electricEnabled, mode: cfg.mode,
      baseT: cfg.baseT, burstSeconds: cfg.burstSeconds, dwellWave: cfg.dwellWave, chargeTick: cfg.chargeTick
    };
  }
  function readConfigFromBridge() {
    if (bridge && typeof bridge.getJumpConfig === 'function') {
      try { cfg = normalizeCfg(JSON.parse(String(bridge.getJumpConfig()))); } catch (e) { /* keep */ }
    }
    updateCfgSummary();
  }
  function updateCfgSummary() {
    if (cfgSummaryEl) {
      cfgSummaryEl.textContent = 'D吸 ' + cfg.dSuction + ' · P吸 ' + cfg.pSuction +
        ' · D震 ' + cfg.dVibration + ' · P震 ' + cfg.pVibration +
        ' · C电 ' + (cfg.electricEnabled ? cfg.cElectric : '关') +
        ' · ' + (cfg.mode === 'hardcore' ? '硬核 T爆' + cfg.burstSeconds + 's' : '标准 T基' + cfg.baseT + 's') +
        (cfg.dwellWave ? ' · 逗留浪' : '') + (cfg.chargeTick ? ' · 蓄力滴答' : '');
    }
    if (badgeEl) badgeEl.textContent = cfg.mode === 'hardcore'
      ? '硬核版 · T爆 ' + cfg.burstSeconds + 's'
      : '标准版 · T基 ' + cfg.baseT + 's';
    document.body.classList.toggle('hardcore', cfg.mode === 'hardcore');
  }

  // ------------------------------------------------------------------ 规则表
  function baselinePct(n) {
    if (n <= 0) return 0;
    if (n <= 3) return 10;
    if (n <= 7) return 20;
    if (n <= 12) return 30;
    return 40;
  }
  function baselineRaw(n) { return baselinePct(n) * cfg.dSuction / 100; }
  function baselineBreathRaw(now, n) {
    var b = baselineRaw(n);
    if (b <= 0) return 0;
    return clamp(b + 0.03 * cfg.dSuction * Math.sin(2 * Math.PI * now / 4000), 0, cfg.dSuction);
  }
  function closingSpecForN(n) {
    if (n <= 2) return { durMs: 1500, peakPct: 70 };
    if (n <= 5) return { durMs: 2500, peakPct: 85 };
    if (n <= 9) return { durMs: 3500, peakPct: 100 };
    if (n <= 14) return { durMs: 5000, peakPct: 100 };
    return { durMs: 6000, peakPct: 100 };
  }
  function perfectSpec(c) {
    return { durMs: Math.min(PERFECT_CAP_MS, PERFECT_BASE_MS + PERFECT_STEP_MS * (c - 1)), peakPct: 100 };
  }
  function jumpDurationSec(q) { return 2 * (VY_BASE + VY_INC * q) / GRAV; }
  function jumpDistanceFor(q) { return VX_MAX * q * jumpDurationSec(q); }
  function standardBurstT(n) { return Math.min(BURST_FALL_CAP, cfg.baseT + n); }
  function isActive() { return state === 'charging' || state === 'flying' || state === 'landing' || state === 'closing' || state === 'bursting'; }

  // ------------------------------------------------------------------ 震动脉冲
  function addVibPulse(startMs, durMs, levelRaw) {
    if (durMs > 0 && levelRaw > 0) vibPulses.push({ start: startMs, end: startMs + durMs, level: levelRaw });
  }
  function pruneVib(now) {
    var keep = [];
    for (var i = 0; i < vibPulses.length; i++) if (vibPulses[i].end > now - 30) keep.push(vibPulses[i]);
    vibPulses = keep;
  }
  function vibAt(now) {
    pruneVib(now);
    var sum = 0;
    for (var i = 0; i < vibPulses.length; i++) {
      var p = vibPulses[i];
      if (p.start <= now && now < p.end) sum += p.level;
    }
    return clamp(Math.round(sum), 0, cfg.dVibration);
  }

  // ------------------------------------------------------------------ 波形
  function threePhase(now, startReal, durMs, startRaw, peakRaw, endRaw) {
    var e = now - startReal;
    if (e < 0) return startRaw;
    if (e < durMs) {
      var p = e / durMs;
      if (p < 0.2) return startRaw + (peakRaw - startRaw) * smooth(p / 0.2);
      if (p < 0.75) return peakRaw;
      return peakRaw + (endRaw - peakRaw) * smooth((p - 0.75) / 0.25);
    }
    return endRaw;
  }
  function landingSuctionRaw(now) {
    if (!landing) return baselineBreathRaw(now, N);
    return threePhase(now, landing.startReal, landing.durMs, landing.startRaw, landing.peakRaw, landing.endRaw);
  }
  function closingSuctionRaw(now) {
    if (!closing) return 0;
    var e = now - closing.startReal, D = cfg.dSuction;
    var end = AIR_BASE_PCT * D / 100;
    if (e < closing.durMs) return threePhase(now, closing.startReal, closing.durMs, closing.startRaw, closing.peakRaw, end);
    var aft = e - closing.durMs;
    if (aft >= AFTERGLOW_MS) return 0;
    var pp = clamp(aft / AFTERGLOW_MS, 0, 1);
    return AIR_BASE_PCT * D / 100 * (1 - pp) * (0.9 + 0.1 * Math.sin(2 * Math.PI * aft / AFTERGLOW_MS));
  }
  function dwellSuctionRaw(now) {
    if (!dwell) return 0;
    return threePhase(now, dwell.startReal, dwell.durMs, dwell.startRaw, dwell.peakRaw, dwell.endRaw);
  }
  function chargeQ(now) {
    if (!charge) return 0;
    return clamp((now - charge.startReal) / T_MAX_MS, 0, 1);
  }
  function chargeSuctionRaw(now) {
    var b = baselineRaw(N), D = cfg.dSuction;
    return clamp(b + (D - b) * chargeQ(now), 0, D);
  }
  function flyingSuctionRaw(now) {
    if (!flight) return AIR_BASE_PCT * cfg.dSuction / 100;
    var air = AIR_BASE_PCT * cfg.dSuction / 100;
    var e = now - flight.startReal;
    if (e < AIR_DROP_MS) return flight.airFrom + (air - flight.airFrom) * smooth(clamp(e / AIR_DROP_MS, 0, 1));
    return air;
  }
  function suctionRawAt(now) {
    if (state === 'landing') return landingSuctionRaw(now);
    if (state === 'closing') return closingSuctionRaw(now);
    if (state === 'charging') return chargeSuctionRaw(now);
    if (state === 'flying') return flyingSuctionRaw(now);
    if (state === 'idle') {
      if (dwell) return dwellSuctionRaw(now);
      return baselineBreathRaw(now, N);
    }
    return 0;
  }
  function sampleSuction(now) {
    if (state === 'bursting') return;
    out.s = clamp(Math.round(suctionRawAt(now)), 0, cfg.dSuction);
    nextSuctionStepAt = now + SUCTION_STEP_MS;
  }
  function burstSnapshot(now) {
    if (!burst) return { s: 0, v: 0, e: 0 };
    var e = now - burst.startReal;
    if (e < burst.rampMs) {
      var k = smooth(clamp(e / burst.rampMs, 0, 1));
      return {
        s: clamp(Math.round(burst.startS + (burst.pS - burst.startS) * k), 0, burst.pS),
        v: clamp(Math.round(burst.startV + (burst.pV - burst.startV) * k), 0, burst.pV),
        e: 0
      };
    }
    var hp = e - burst.rampMs;
    if (hp < burst.Tms) {
      var on = (hp % 500) < 250;
      return {
        s: burst.pS,
        v: on ? burst.pV : 0,
        e: (burst.electricEnabled && burst.cElectric > 0 && on) ? burst.cElectric : 0
      };
    }
    return { s: 0, v: 0, e: 0 };
  }
  function sendOutput(now, force) {
    var changed = out.s !== lastSent.s || out.v !== lastSent.v || out.e !== lastSent.e;
    if (force || changed) {
      if (bridge && typeof bridge.jumpOutput === 'function') {
        try { bridge.jumpOutput(out.s, out.v, out.e); } catch (e) { /* ignore */ }
      }
      lastSent = { s: out.s, v: out.v, e: out.e };
      lastSentReal = now;
    }
  }
  function zeroAndStopNative(now) {
    out = { s: 0, v: 0, e: 0 }; lastSent = { s: 0, v: 0, e: 0 }; lastSentReal = now;
    if (bridge) {
      try { if (typeof bridge.jumpOutput === 'function') bridge.jumpOutput(0, 0, 0); } catch (e) { /* ignore */ }
      try { if (typeof bridge.jumpStop === 'function') bridge.jumpStop(); } catch (e) { /* ignore */ }
    }
  }

  // ------------------------------------------------------------------ 平台与场景
  function makePlatform(x, width, special, colorIdx) {
    return {
      x: x, width: width, special: !!special, dwellUsed: false, dwellCancelled: false,
      color: PLATFORM_COLORS[colorIdx !== undefined ? colorIdx : Math.floor(Math.random() * PLATFORM_COLORS.length)]
    };
  }
  function generateNext(cur) {
    var dir = Math.random() < 0.5 ? -1 : 1;
    var dist = NEXT_DIST_MIN + Math.random() * (NEXT_DIST_MAX - NEXT_DIST_MIN);
    var width = PLATFORM_W_MIN + Math.random() * (PLATFORM_W_MAX - PLATFORM_W_MIN);
    var special = cfg.dwellWave && Math.random() < 0.3;
    return makePlatform(cur.x + dir * dist, width, special);
  }
  function resetBoard(now) {
    platforms = []; floaters = []; ripples = [];
    current = makePlatform(0, 86, false, 0);
    current.dwellUsed = true; current.dwellCancelled = true;
    next = generateNext(current);
    platforms.push(current, next);
    camX = camTargetX = (current.x + next.x) / 2;
    pawn.x = current.x; pawn.rot = 0; pawn.squash = 1;
    standSince = now;
  }
  function trimPlatforms() {
    while (platforms.length > 7) {
      var idx = -1;
      for (var i = 0; i < platforms.length; i++) {
        if (platforms[i] !== current && platforms[i] !== next) { idx = i; break; }
      }
      if (idx < 0) break;
      platforms.splice(idx, 1);
    }
  }
  function screenX(worldX) { return W / 2 + (worldX - camX); }
  function addFloater(text, color, worldX, yOff, durMs) {
    floaters.push({ text: text, color: color, worldX: worldX, yOff: yOff || 0, startReal: nowMs(), durMs: durMs || 900 });
  }
  function addRipple(worldX, color, durMs) {
    ripples.push({ worldX: worldX, startReal: nowMs(), durMs: durMs || 650, color: color || '#ffffff' });
  }

  // ------------------------------------------------------------------ 开始 / 蓄力 / 释放
  function resetToIdle(now) {
    state = 'idle'; N = 0; perfectStreak = 0; charge = null; flight = null; landing = null; dwell = null;
    closing = null; burst = null; result = null; vibPulses = []; nextSuctionStepAt = 0; nextChargeTickAt = 0;
    activePointer = null; activeKey = false; suppressSpace = false; sessionStarted = false; readyHint = '';
    resetBoard(now);
    out = { s: 0, v: 0, e: 0 }; lastSent = { s: 0, v: 0, e: 0 }; lastSentReal = now;
    updateCfgSummary(); updateUi(now); draw(now);
  }

  function beginCharge(now, source, pointerId) {
    if (state !== 'idle') return false;
    if (bridge && !sessionStarted) {
      if (!nativeReady) { readyHint = '尚未就绪，请先连接啵啵贝并停止声控采集'; updateUi(now); return false; }
      var res = '跳一跳启动失败';
      try { res = String(bridge.jumpStart()); } catch (err) { res = '跳一跳启动失败：' + err; }
      if (res !== 'OK') { readyHint = res || '暂时无法开始'; updateUi(now); return false; }
      sessionStarted = true;
      readConfigFromBridge();
    }
    readyHint = '';
    // 取消未触发的逗留；若逗留浪正在播放，按实现约定由蓄力接管（该平台仍记为已使用）
    if (dwell) dwell = null;
    if (current && current.special && !current.dwellUsed) current.dwellCancelled = true;
    vibPulses = [];
    charge = { startReal: now, source: source || 'pointer', pointerId: pointerId };
    state = 'charging';
    nextChargeTickAt = now + 250;
    nextSuctionStepAt = now;
    sampleSuction(now);
    out.v = vibAt(now); out.e = 0;
    sendOutput(now, true);
    updateUi(now); draw(now);
    return true;
  }

  function cancelCharge(now) {
    if (state !== 'charging') return;
    charge = null; activePointer = null; activeKey = false; vibPulses = [];
    state = 'idle'; out.v = 0; out.e = 0;
    nextSuctionStepAt = now; sampleSuction(now);
    sendOutput(now, true); updateUi(now); draw(now);
  }

  function releaseJump(now, auto) {
    if (state !== 'charging' || !charge) return false;
    var q = clamp((now - charge.startReal) / T_MAX_MS, 0, 1);
    var dur = jumpDurationSec(q), dist = jumpDistanceFor(q);
    var dir = (next.x >= current.x) ? 1 : -1;
    flight = {
      startReal: now, durMs: dur * 1000, durSec: dur, q: q, dir: dir,
      startX: current.x, endX: current.x + dir * dist, airFrom: out.s,
      targetX: next.x, targetWidth: next.width, targetRef: next
    };
    vibPulses = [];
    addVibPulse(now, 150, 0.5 * cfg.dVibration);
    charge = null; activePointer = null; activeKey = false;
    state = 'flying';
    out.v = vibAt(now); out.e = 0;
    sendOutput(now, true); updateUi(now); draw(now);
    return true;
  }

  function resolveLanding(now) {
    if (state !== 'flying' || !flight) return;
    var f = flight; flight = null;
    var target = f.targetRef;
    var dx = Math.abs(f.endX - target.x);
    var support = Math.max(4, target.width / 2 - PAWN_FOOT_HALF);
    var success = dx <= support;
    var perfect = success && dx <= PERFECT_ZONE;
    pawn.x = f.endX; pawn.rot = f.dir * (success ? 0 : 0.7);
    if (!success) { failLanding(now); return; }

    current = target;
    current.dwellUsed = false; current.dwellCancelled = false;
    N++;
    if (perfect) {
      perfectStreak++;
      var ps = perfectSpec(perfectStreak);
      landing = {
        startReal: now, durMs: ps.durMs, peakPct: ps.peakPct, perfect: true, N_at: N, c_at: perfectStreak,
        startRaw: AIR_BASE_PCT * cfg.dSuction / 100, peakRaw: cfg.dSuction, endRaw: baselineRaw(N)
      };
      vibPulses = [];
      addVibPulse(now, 150, 0.6 * cfg.dVibration);
      addVibPulse(now + 250, 150, 0.6 * cfg.dVibration);
      addFloater('完美 ×' + perfectStreak, '#ffd166', current.x, -112, 950);
      addRipple(current.x, '#ffe08a', 700);
    } else {
      perfectStreak = 0;
      landing = {
        startReal: now, durMs: LANDING_NORMAL_MS, peakPct: 80, perfect: false, N_at: N, c_at: 0,
        startRaw: AIR_BASE_PCT * cfg.dSuction / 100, peakRaw: 0.8 * cfg.dSuction, endRaw: baselineRaw(N)
      };
      vibPulses = [];
      addVibPulse(now, 200, 0.4 * cfg.dVibration);
      addFloater('稳稳落地 +1', '#bfe8ff', current.x, -110, 800);
      addRipple(current.x, '#bfe8ff', 600);
    }
    pawn.x = current.x; pawn.rot = 0;
    next = generateNext(current);
    platforms.push(next); trimPlatforms();
    camTargetX = (current.x + next.x) / 2;
    state = 'landing';
    nextSuctionStepAt = now; sampleSuction(now);
    sendOutput(now, true); updateUi(now); draw(now);
  }

  function finishLanding(now) {
    if (!landing) return;
    landing = null; state = 'idle'; standSince = now; vibPulses = [];
    nextSuctionStepAt = now; sampleSuction(now);
    sendOutput(now, true); updateUi(now); draw(now);
  }

  function failLanding(now) {
    if (!flight) { /* flight already taken by resolveLanding */ }
    vibPulses = [];
    if (cfg.mode === 'standard' && N === 0) {
      result = { type: 'cold', mode: 'standard', N: 0 };
      state = 'result';
      zeroAndStopNative(now); updateUi(now); draw(now);
      return;
    }
    triggerBurst(now);
  }

  function triggerBurst(now) {
    var hard = cfg.mode === 'hardcore';
    var T = hard ? cfg.burstSeconds : standardBurstT(N);
    var could = hard ? null : closingSpecForN(N).durMs / 1000;
    var rawT = cfg.baseT + N;
    clearDwell();
    landing = null; closing = null; vibPulses = []; floaters = [];
    burst = {
      startReal: now, rampMs: BURST_RAMP_MS, Tms: T * 1000, tSec: T,
      startS: out.s, startV: out.v, pS: cfg.pSuction, pV: cfg.pVibration,
      cElectric: cfg.cElectric, electricEnabled: cfg.electricEnabled
    };
    result = {
      type: 'burst', mode: cfg.mode, N: N, burstSec: T, baseT: cfg.baseT,
      couldSealSec: could, capped: !hard && rawT > BURST_FALL_CAP
    };
    state = 'bursting';
    out = burstSnapshot(now);
    sendOutput(now, true); updateUi(now); draw(now);
  }

  function endBurst(now) {
    burst = null; state = 'result';
    zeroAndStopNative(now); updateUi(now); draw(now);
  }

  function clearDwell() { dwell = null; }

  function startDwell(now) {
    if (dwell || !current || !current.special || current.dwellUsed || current.dwellCancelled) return false;
    var b = baselineRaw(N);
    dwell = { startReal: now, durMs: DWELL_WAVE_MS, startRaw: b, peakRaw: cfg.dSuction, endRaw: b };
    current.dwellUsed = true;
    vibPulses = [];
    for (var i = 0; i < 3; i++) addVibPulse(now + i * 250, 150, 0.6 * cfg.dVibration);
    nextSuctionStepAt = now; sampleSuction(now);
    addFloater('逗留浪', '#ffd166', current.x, -112, 1000);
    addRipple(current.x, '#ffd166', 1000);
    sendOutput(now, true); updateUi(now); draw(now);
    return true;
  }

  function handleClose(now) {
    if (cfg.mode !== 'standard' || state !== 'idle' || N < 1) return false;
    if (dwell) dwell = null;
    var spec = closingSpecForN(N);
    vibPulses = [];
    closing = {
      startReal: now, durMs: spec.durMs, peakPct: spec.peakPct, totalMs: spec.durMs + AFTERGLOW_MS,
      N_at: N, startRaw: out.s, peakRaw: spec.peakPct * cfg.dSuction / 100
    };
    state = 'closing';
    nextSuctionStepAt = now; sampleSuction(now);
    addRipple(current.x, '#ffe08a', 900);
    sendOutput(now, true); updateUi(now); draw(now);
    return true;
  }
  function finishClosing(now) {
    if (!closing) return;
    var durSec = closing.durMs / 1000, nAt = closing.N_at;
    closing = null; state = 'result';
    result = { type: 'close', mode: 'standard', N: nAt, waveSec: durSec };
    zeroAndStopNative(now); updateUi(now); draw(now);
  }

  function emergency(now) {
    if (!isActive()) return;
    charge = null; flight = null; landing = null; dwell = null; closing = null; burst = null;
    vibPulses = []; activePointer = null; activeKey = false; suppressSpace = false;
    result = { type: 'abort', reason: '紧急停止（X / 红色按钮）' };
    state = 'result';
    zeroAndStopNative(now); updateUi(now); draw(now);
  }
  function forceStop(reason) {
    var now = nowMs();
    if (isActive()) {
      charge = null; flight = null; landing = null; dwell = null; closing = null; burst = null;
      vibPulses = []; activePointer = null; activeKey = false; suppressSpace = false;
      result = { type: 'abort', reason: reason || '原生已强制停止' };
      state = 'result';
      zeroAndStopNative(now); updateUi(now); draw(now);
    } else {
      resetToIdle(now);
    }
  }

  // ------------------------------------------------------------------ 主循环
  function updateAmbient(dt) {
    ambientTime += dt;
    camX += (camTargetX - camX) * (1 - Math.exp(-dt * 9));
    for (var i = floaters.length - 1; i >= 0; i--) {
      if (nowMs() - floaters[i].startReal >= floaters[i].durMs) floaters.splice(i, 1);
    }
    for (var j = ripples.length - 1; j >= 0; j--) {
      if (nowMs() - ripples[j].startReal >= ripples[j].durMs) ripples.splice(j, 1);
    }
  }

  function updateFrame(dtMs) {
    var now = nowMs();
    var dt = clamp(dtMs / 1000, 0, 0.05);
    updateAmbient(dt);
    pruneVib(now);

    if (state === 'idle') {
      pawn.x = current.x; pawn.rot = 0; pawn.squash = 1;
      if (dwell) {
        if (now - dwell.startReal >= dwell.durMs) {
          dwell = null; nextSuctionStepAt = now; sampleSuction(now); sendOutput(now, true);
        } else if (now >= nextSuctionStepAt) sampleSuction(now);
      } else {
        if (cfg.dwellWave && current && current.special && !current.dwellUsed && !current.dwellCancelled &&
            now - standSince >= DWELL_DELAY_MS) {
          startDwell(now);
        } else if (now >= nextSuctionStepAt) sampleSuction(now);
      }
      out.v = vibAt(now); out.e = 0;
    } else if (state === 'charging') {
      var elapsed = now - charge.startReal;
      var q = clamp(elapsed / T_MAX_MS, 0, 1);
      charge.q = q; charge.elapsed = elapsed;
      pawn.x = current.x; pawn.rot = 0; pawn.squash = 1 - 0.30 * q;
      if (cfg.chargeTick) {
        var guard = 0;
        while (nextChargeTickAt <= now && nextChargeTickAt - charge.startReal < AUTO_RELEASE_AT_MS && guard++ < 40) {
          var tt = nextChargeTickAt;
          var qt = clamp((tt - charge.startReal) / T_MAX_MS, 0, 1);
          addVibPulse(tt, 80, (0.20 + 0.30 * qt) * cfg.dVibration);
          nextChargeTickAt += 250;
        }
      }
      if (now >= nextSuctionStepAt) {
        sampleSuction(now);
        // keep cadence aligned to 250ms from charge start
        var baseStep = charge.startReal + SUCTION_STEP_MS * Math.floor(elapsed / SUCTION_STEP_MS + 1e-9) + SUCTION_STEP_MS;
        nextSuctionStepAt = Math.max(baseStep, now + 5);
      }
      out.v = vibAt(now); out.e = 0;
      if (elapsed >= AUTO_RELEASE_AT_MS) {
        releaseJump(now, true);
      }
    } else if (state === 'flying') {
      if (flight) {
        var fe = now - flight.startReal;
        var t = clamp(fe / flight.durMs, 0, 1);
        pawn.x = flight.startX + (flight.endX - flight.startX) * t;
        pawn.rot = flight.dir * 0.24 * Math.sin(Math.PI * t);
        pawn.squash = 1;
        out.s = clamp(Math.round(flyingSuctionRaw(now)), 0, cfg.dSuction);
        out.v = vibAt(now); out.e = 0;
        if (fe >= flight.durMs) resolveLanding(now);
      }
    } else if (state === 'landing') {
      pawn.x = current.x; pawn.rot = 0; pawn.squash = 1;
      if (now - landing.startReal >= landing.durMs) finishLanding(now);
      else if (now >= nextSuctionStepAt) sampleSuction(now);
      out.v = vibAt(now); out.e = 0;
    } else if (state === 'closing') {
      pawn.x = current.x; pawn.rot = 0; pawn.squash = 1;
      if (now - closing.startReal >= closing.totalMs) finishClosing(now);
      else if (now >= nextSuctionStepAt) sampleSuction(now);
      out.v = vibAt(now); out.e = 0;
    } else if (state === 'bursting') {
      if (burst) {
        if (now - burst.startReal >= burst.rampMs + burst.Tms) endBurst(now);
        else out = burstSnapshot(now);
      }
    }

    if (isActive() || state === 'idle') sendOutput(now, false);
    else if (state === 'result') out = { s: 0, v: 0, e: 0 };
    updateUi(now); draw(now);
  }

  function frame() {
    var now = nowMs();
    var dt = Math.min(50, Math.max(0, now - lastFrameReal));
    lastFrameReal = now;
    updateFrame(dt);
    if (!manualMode) requestAnimationFrame(frame);
  }

  // ------------------------------------------------------------------ UI
  function stateLabel() {
    if (state === 'idle') return dwell ? '逗留浪' : '站立待机';
    if (state === 'charging') return '蓄力中';
    if (state === 'flying') return '腾空中';
    if (state === 'landing') return '落地浪';
    if (state === 'closing') return '收手结算';
    if (state === 'bursting') return '爆表中';
    if (state === 'result') return '已结束';
    return state;
  }
  function resultTitle(r) {
    if (r.type === 'close') return '收手成功';
    if (r.type === 'cold') return '试跳失败';
    if (r.type === 'burst') return r.mode === 'hardcore' ? '硬核版 · 爆表归零' : '爆表 · 已归零';
    return '已中止';
  }
  function resultText(r) {
    if (r.type === 'close') {
      return '标准版 · 连续落地 ' + r.N + ' 次 · 收手成功 · 收官浪 ' + secText(r.waveSec) + ' 秒';
    }
    if (r.type === 'cold') {
      return '标准版 · 试跳失败 · 未成功落地 · 未触发爆表';
    }
    if (r.type === 'burst') {
      if (r.mode === 'standard') {
        var part = r.baseT + ' + ' + r.N + ' = ' + r.burstSec + ' 秒' + (r.capped ? '（封顶）' : '');
        return '标准版 · 连续落地 ' + r.N + ' 次 · 本可收手：' + secText(r.couldSealSec) +
          ' 秒 → 实际兑现：0；爆表：' + part + ' · 已归零，可立即再来一局';
      }
      return '硬核版 · 连续落地 ' + r.N + ' 次 · 爆表：' + r.burstSec + ' 秒 · 已归零，可立即再来一局';
    }
    return '已中止 · ' + (r.reason || '中止') + '\n三通道已立即归零，不计成绩、不进入奖励或惩罚。';
  }

  function updateUi(now) {
    var qNow = state === 'charging' ? chargeQ(now) : 0;
    nEl.textContent = String(N);
    cEl.textContent = String(perfectStreak);
    qEl.textContent = Math.round(qNow * 100) + '%';
    outEl.textContent = out.s + ' / ' + out.v + ' / ' + out.e;
    updateCfgSummary();

    var showOverlay = state === 'result' && !!result;
    overlayEl.classList.toggle('hidden', !showOverlay);
    if (showOverlay) {
      var t = resultTitle(result), s = resultText(result);
      if (ovTitleEl.textContent !== t) ovTitleEl.textContent = t;
      if (ovSubEl.textContent !== s) ovSubEl.textContent = s;
    }

    var holdLabel = '按住蓄力（空格）', holdEnabled = true, holdDisabledLook = false;
    if (state === 'idle') {
      holdLabel = '按住蓄力（空格）';
    } else if (state === 'charging') {
      holdLabel = '松手起跳…';
    } else if (state === 'flying') {
      holdLabel = '腾空中…'; holdDisabledLook = true;
    } else if (state === 'landing') {
      holdLabel = '落地浪…'; holdDisabledLook = true;
    } else if (state === 'closing') {
      holdLabel = '收手结算中…'; holdDisabledLook = true;
    } else if (state === 'bursting') {
      holdLabel = '爆表中…'; holdDisabledLook = true;
    } else if (state === 'result') {
      holdLabel = '再来一局（空格）';
    }
    if (btnHold.textContent !== holdLabel) btnHold.textContent = holdLabel;
    btnHold.disabled = holdDisabledLook;
    btnHold.classList.toggle('holding', state === 'charging');
    btnHold.setAttribute('aria-disabled', holdDisabledLook ? 'true' : 'false');

    var closeEnabled = cfg.mode === 'standard' && state === 'idle' && N >= 1;
    btnClose.style.display = cfg.mode === 'hardcore' ? 'none' : '';
    btnClose.disabled = !closeEnabled;
    btnEmergency.disabled = !isActive();

    var stat = '';
    if (state === 'idle') {
      if (dwell) {
        var dr = Math.max(0, DWELL_WAVE_MS - (now - dwell.startReal));
        stat = '逗留浪 · 峰值 100%×D吸 · 2.0 秒 · 剩余 ' + secText(dr / 1000) + ' 秒 · 不改变 N / c';
      } else {
        stat = readyHint || (nativeReady
          ? (sessionStarted ? '站立待机' : '待机') + ' · 按住画面 / 空格 / 按钮蓄力，松开起跳' +
            (cfg.mode === 'standard' && N >= 1 ? ' · ↓ / 收手可结算' : (cfg.mode === 'hardcore' ? ' · 硬核版：摔落必爆表' : ''))
          : '等待蓝牙连接就绪…');
      }
    } else if (state === 'charging') {
      stat = '蓄力中 · q=' + Math.round(qNow * 100) + '% · 松手起跳' +
        (qNow >= 1 ? ' · 满蓄后继续按住 ' + Math.max(0, secText((AUTO_RELEASE_AT_MS - (now - charge.startReal)) / 1000)) + ' 秒将自动脱手' : ' · 满蓄需 2.5 秒');
    } else if (state === 'flying') {
      stat = '腾空中 · 输入无效 · 吮吸降至 15%×D吸并保持 · 等待落地判定';
    } else if (state === 'landing' && landing) {
      stat = (landing.perfect ? '完美落地' : '普通落地') + ' · 落地浪 ' + secText(landing.durMs / 1000) + ' 秒 / 峰值 ' + landing.peakPct + '% · 剩余 ' + secText(Math.max(0, landing.durMs - (now - landing.startReal)) / 1000) + ' 秒';
    } else if (state === 'closing' && closing) {
      var ce = now - closing.startReal;
      if (ce < closing.durMs) stat = '收官浪 ' + secText(closing.durMs / 1000) + ' 秒 · 峰值 ' + closing.peakPct + '%×D吸 · 剩余 ' + ceilSec(closing.durMs - ce) + ' 秒';
      else stat = '收手余韵 · 约 15%×D吸 呼吸渐隐 4 秒 · 剩余 ' + ceilSec(closing.totalMs - ce) + ' 秒';
    } else if (state === 'bursting' && burst) {
      var left = Math.max(0, burst.rampMs + burst.Tms - (now - burst.startReal));
      stat = '爆表中 · 剩余 ' + secText(left / 1000) + ' 秒 · P吸 ' + burst.pS + ' 恒定 · 震动 2Hz 重击';
    } else if (state === 'result' && result) {
      stat = result.type === 'abort' ? '已中止 · 不计成绩' : '本局结束 · 可立刻再来一局';
    }
    if (statusEl.textContent !== stat) statusEl.textContent = stat;
  }

  // ------------------------------------------------------------------ 绘制
  function roundRect(c, x, y, w, h, r) {
    r = Math.min(r, w / 2, h / 2);
    c.beginPath();
    c.moveTo(x + r, y);
    c.arcTo(x + w, y, x + w, y + h, r);
    c.arcTo(x + w, y + h, x, y + h, r);
    c.arcTo(x, y + h, x, y, r);
    c.arcTo(x, y, x + w, y, r);
    c.closePath();
  }

  function drawBackdrop() {
    var g = ctx.createLinearGradient(0, 0, 0, H);
    g.addColorStop(0, '#e8eaf3');
    g.addColorStop(0.5, '#d5dae8');
    g.addColorStop(1, '#b8c0d4');
    ctx.fillStyle = g; ctx.fillRect(0, 0, W, H);
    // soft window light
    var sun = ctx.createRadialGradient(318, 128, 8, 318, 128, 230);
    sun.addColorStop(0, 'rgba(255,255,255,0.66)');
    sun.addColorStop(0.45, 'rgba(255,247,224,0.22)');
    sun.addColorStop(1, 'rgba(255,255,255,0)');
    ctx.fillStyle = sun; ctx.fillRect(0, 0, W, H);
    // distant geometric silhouettes
    ctx.fillStyle = 'rgba(121,137,178,0.10)';
    for (var i = 0; i < 9; i++) {
      var bw = 52 + (i % 3) * 26, bh = 58 + ((i * 37) % 100);
      ctx.fillRect(24 + i * 46, 388 - bh, bw, bh + 60);
    }
    // drifting soft dots
    for (var k = 0; k < 18; k++) {
      var x = ((k * 97 + ambientTime * (6 + k % 5)) % (W + 40)) - 20;
      var y = 40 + ((k * 53) % 330);
      ctx.fillStyle = 'rgba(255,255,255,' + (0.14 + (k % 4) * 0.04).toFixed(2) + ')';
      ctx.beginPath(); ctx.arc(x, y, 2 + (k % 3), 0, Math.PI * 2); ctx.fill();
    }
    // floor
    var floor = ctx.createLinearGradient(0, 500, 0, H);
    floor.addColorStop(0, 'rgba(155,168,198,0.0)');
    floor.addColorStop(0.35, 'rgba(148,161,194,0.45)');
    floor.addColorStop(1, 'rgba(113,128,164,0.72)');
    ctx.fillStyle = floor; ctx.fillRect(0, 500, W, 100);
    ctx.strokeStyle = 'rgba(255,255,255,0.25)'; ctx.lineWidth = 1;
    ctx.beginPath(); ctx.moveTo(0, 522); ctx.lineTo(W, 522); ctx.stroke();
  }

  function drawPlatform(p) {
    var sx = screenX(p.x);
    if (sx < -90 || sx > W + 90) return;
    var half = p.width / 2;
    var isCurrent = p === current, isNext = p === next;
    // floor shadow
    ctx.fillStyle = 'rgba(42,52,92,0.18)';
    ctx.beginPath(); ctx.ellipse(sx, TOP_Y + 88, half * 1.03, 9, 0, 0, Math.PI * 2); ctx.fill();
    // body（先铺实色，再叠加不透明感更强的明暗，避免彩色被灰色背景吃掉）
    ctx.fillStyle = p.color;
    roundRect(ctx, sx - half + 4, TOP_Y + 3, p.width - 8, 80, 15); ctx.fill();
    var side = ctx.createLinearGradient(sx - half, 0, sx + half, 0);
    side.addColorStop(0, 'rgba(255,255,255,0.14)'); side.addColorStop(0.36, 'rgba(255,255,255,0)');
    side.addColorStop(0.68, 'rgba(10,18,48,0.10)'); side.addColorStop(1, 'rgba(10,18,48,0.34)');
    ctx.fillStyle = side;
    roundRect(ctx, sx - half + 4, TOP_Y + 3, p.width - 8, 80, 15); ctx.fill();
    ctx.fillStyle = 'rgba(18,28,56,0.18)';
    roundRect(ctx, sx - half + 4, TOP_Y + 62, p.width - 8, 21, 12); ctx.fill();
    // top slab
    ctx.fillStyle = p.color;
    roundRect(ctx, sx - half, TOP_Y - 9, p.width, 22, 11); ctx.fill();
    var topGrad = ctx.createLinearGradient(sx - half, 0, sx + half, 0);
    topGrad.addColorStop(0, 'rgba(255,255,255,0.45)'); topGrad.addColorStop(0.32, 'rgba(255,255,255,0.05)');
    topGrad.addColorStop(0.72, 'rgba(10,18,48,0.06)'); topGrad.addColorStop(1, 'rgba(10,18,48,0.26)');
    ctx.fillStyle = topGrad;
    roundRect(ctx, sx - half, TOP_Y - 9, p.width, 22, 11); ctx.fill();
    ctx.strokeStyle = isCurrent ? 'rgba(255,255,255,0.85)' : (isNext ? 'rgba(255,255,255,0.55)' : 'rgba(255,255,255,0.25)');
    ctx.lineWidth = isCurrent ? 2 : 1.4;
    roundRect(ctx, sx - half, TOP_Y - 9, p.width, 22, 11); ctx.stroke();
    // top highlight line
    ctx.fillStyle = 'rgba(255,255,255,0.36)'; ctx.fillRect(sx - half + 11, TOP_Y - 5, p.width - 22, 2.5);
    // center notch (perfect center hint)
    ctx.fillStyle = 'rgba(255,255,255,0.55)';
    ctx.beginPath(); ctx.arc(sx, TOP_Y + 1, 2.3, 0, Math.PI * 2); ctx.fill();
    // special platform decoration
    if (p.special) {
      ctx.fillStyle = 'rgba(255,238,180,0.92)';
      ctx.beginPath(); ctx.arc(sx, TOP_Y + 42, 12, 0, Math.PI * 2); ctx.fill();
      ctx.fillStyle = '#71511f'; ctx.font = 'bold 16px sans-serif';
      ctx.textAlign = 'center'; ctx.textBaseline = 'middle'; ctx.fillText('♪', sx, TOP_Y + 43);
    } else {
      ctx.fillStyle = 'rgba(255,255,255,0.22)';
      roundRect(ctx, sx - 9, TOP_Y + 34, 18, 22, 5); ctx.fill();
    }
    // next marker breathing
    if (isNext) {
      var pulse = 0.5 + 0.5 * Math.sin(ambientTime * 3.2);
      ctx.strokeStyle = 'rgba(255,255,255,' + (0.20 + 0.22 * pulse).toFixed(3) + ')';
      ctx.lineWidth = 1.5;
      ctx.beginPath(); ctx.ellipse(sx, TOP_Y + 1, half * 0.55, 7, 0, 0, Math.PI * 2); ctx.stroke();
    }
  }

  function drawRipples(now) {
    for (var i = 0; i < ripples.length; i++) {
      var rp = ripples[i]; var t = clamp((now - rp.startReal) / rp.durMs, 0, 1);
      if (t >= 1) continue;
      var sx = screenX(rp.worldX);
      ctx.save(); ctx.globalAlpha = (1 - t) * 0.55;
      ctx.strokeStyle = rp.color; ctx.lineWidth = 2.6;
      ctx.beginPath(); ctx.ellipse(sx, TOP_Y + 1, 24 + t * 52, 6 + t * 11, 0, 0, Math.PI * 2); ctx.stroke();
      ctx.restore();
    }
  }

  function drawShadow() {
    var cx = screenX(pawn.x);
    var lift = 0;
    if (state === 'flying' && flight) {
      var t = clamp((nowMs() - flight.startReal) / flight.durMs, 0, 1);
      lift = 4 * flight.dir * 0; // keep vertical only for lift
      var fs = Math.sin(Math.PI * t);
      lift = fs * 104;
    }
    var scale = clamp(1 - lift / 260, 0.42, 1);
    ctx.save(); ctx.globalAlpha = 0.24 * scale + 0.06;
    ctx.fillStyle = '#1b244a';
    ctx.beginPath(); ctx.ellipse(cx, TOP_Y + 4, 21 * scale, 5.5 * scale, 0, 0, Math.PI * 2); ctx.fill();
    ctx.restore();
  }

  function drawPawn() {
    var now = nowMs();
    var cx = screenX(pawn.x);
    var lift = 0;
    if (state === 'flying' && flight) {
      var t = clamp((now - flight.startReal) / flight.durMs, 0, 1);
      var eSec = (now - flight.startReal) / 1000;
      var vy = VY_BASE + VY_INC * flight.q;
      lift = Math.max(0, vy * eSec - 0.5 * GRAV * eSec * eSec);
    }
    var baseY = TOP_Y - lift;
    var sq = state === 'charging' ? pawn.squash : 1;
    var rot = pawn.rot || 0;
    var bodyH = 40 * sq, headR = 10.3;
    ctx.save();
    ctx.translate(cx, baseY);
    ctx.rotate(rot);
    // feet/base
    ctx.fillStyle = '#1c2a55';
    ctx.beginPath(); ctx.ellipse(0, -2, 15.5, 5, 0, 0, Math.PI * 2); ctx.fill();
    // body tapered
    var bg = ctx.createLinearGradient(-13, -bodyH, 13, 0);
    bg.addColorStop(0, '#4b68b8'); bg.addColorStop(0.55, '#2e4589'); bg.addColorStop(1, '#1f3069');
    ctx.fillStyle = bg;
    ctx.beginPath();
    ctx.moveTo(-12, -2);
    ctx.bezierCurveTo(-15, -bodyH * 0.38, -9, -bodyH * 0.82, -4.5, -bodyH);
    ctx.lineTo(4.5, -bodyH);
    ctx.bezierCurveTo(9, -bodyH * 0.82, 15, -bodyH * 0.38, 12, -2);
    ctx.closePath(); ctx.fill();
    ctx.strokeStyle = 'rgba(15,25,60,0.55)'; ctx.lineWidth = 1.6; ctx.stroke();
    // sash / highlight
    ctx.strokeStyle = 'rgba(255,255,255,0.30)'; ctx.lineWidth = 3.2; ctx.lineCap = 'round';
    ctx.beginPath(); ctx.moveTo(5, -bodyH * 0.82); ctx.quadraticCurveTo(9, -bodyH * 0.45, 5.5, -8); ctx.stroke();
    ctx.strokeStyle = '#ffc46b'; ctx.lineWidth = 4.2;
    ctx.beginPath(); ctx.moveTo(-10.5, -bodyH * 0.72); ctx.quadraticCurveTo(0, -bodyH * 0.62, 10.5, -bodyH * 0.72); ctx.stroke();
    // scarf tail
    ctx.fillStyle = '#ff9a52';
    ctx.beginPath(); ctx.moveTo(-9, -bodyH * 0.72); ctx.lineTo(-22, -bodyH * 0.58); ctx.lineTo(-17, -bodyH * 0.47); ctx.closePath(); ctx.fill();
    // head
    var hy = -(bodyH + headR - 2.5);
    var hg = ctx.createRadialGradient(-3, hy - 4, 1, 0, hy, headR + 2);
    hg.addColorStop(0, '#fff8e8'); hg.addColorStop(0.65, '#f3e1c4'); hg.addColorStop(1, '#d8bf9c');
    ctx.fillStyle = hg;
    ctx.beginPath(); ctx.arc(0, hy, headR, 0, Math.PI * 2); ctx.fill();
    ctx.strokeStyle = '#9a8065'; ctx.lineWidth = 1.6; ctx.stroke();
    // cap/hair accent
    ctx.fillStyle = '#273d7e';
    ctx.beginPath(); ctx.arc(0, hy - 1, headR + 0.4, Math.PI * 1.08, Math.PI * 1.92); ctx.quadraticCurveTo(0, hy - 10, -headR, hy - 2); ctx.fill();
    // little highlights
    ctx.fillStyle = 'rgba(255,255,255,0.45)';
    ctx.beginPath(); ctx.arc(-3.2, hy - 2.8, 2.3, 0, Math.PI * 2); ctx.fill();
    ctx.restore();

    // charge meter next to pawn
    if (state === 'charging') {
      var q = chargeQ(now);
      var bx = cx + 23, by = TOP_Y - 86, bw = 7, bh = 54;
      ctx.save();
      ctx.fillStyle = 'rgba(24,38,74,0.30)'; roundRect(ctx, bx, by, bw, bh, 3.5); ctx.fill();
      var cg = ctx.createLinearGradient(0, by + bh, 0, by);
      cg.addColorStop(0, '#5fd5b5'); cg.addColorStop(0.55, '#ffd166'); cg.addColorStop(1, '#ff6b78');
      ctx.fillStyle = cg;
      var fh = Math.max(0, bh * q);
      roundRect(ctx, bx, by + bh - fh, bw, fh, 3.5); ctx.fill();
      ctx.strokeStyle = 'rgba(255,255,255,0.75)'; ctx.lineWidth = 1.2; roundRect(ctx, bx, by, bw, bh, 3.5); ctx.stroke();
      ctx.restore();
    }
  }

  function drawFloaters(now) {
    for (var i = 0; i < floaters.length; i++) {
      var f = floaters[i]; var t = clamp((now - f.startReal) / f.durMs, 0, 1);
      if (t >= 1) continue;
      var sx = screenX(f.worldX);
      var y = TOP_Y - 96 + f.yOff * 0 + -40 * smooth(t);
      var alpha = t < 0.15 ? t / 0.15 : 1 - clamp((t - 0.55) / 0.45, 0, 1);
      ctx.save(); ctx.globalAlpha = alpha; ctx.textAlign = 'center'; ctx.textBaseline = 'middle';
      ctx.font = '800 17px -apple-system, "Microsoft YaHei", sans-serif';
      ctx.lineJoin = 'round'; ctx.lineWidth = 5; ctx.strokeStyle = 'rgba(24,36,70,0.62)';
      ctx.strokeText(f.text, sx, y); ctx.fillStyle = f.color; ctx.fillText(f.text, sx, y);
      ctx.restore();
    }
  }

  function drawScorePill() {
    ctx.save();
    var w = 106, h = perfectStreak > 0 ? 82 : 64;
    ctx.fillStyle = 'rgba(20,34,72,0.38)'; roundRect(ctx, 16, 16, w, h, 18); ctx.fill();
    ctx.strokeStyle = 'rgba(255,255,255,0.30)'; ctx.lineWidth = 1.3; roundRect(ctx, 16, 16, w, h, 18); ctx.stroke();
    ctx.textAlign = 'left'; ctx.textBaseline = 'alphabetic';
    ctx.fillStyle = '#ffffff'; ctx.font = '900 34px "Arial Black", -apple-system, "Microsoft YaHei", sans-serif';
    ctx.fillText(String(N), 31, 51);
    ctx.fillStyle = 'rgba(255,255,255,0.90)'; ctx.font = '700 11px -apple-system, "Microsoft YaHei", sans-serif';
    ctx.fillText('连续落地', 31, 68);
    if (perfectStreak > 0) {
      ctx.fillStyle = '#ffe08a'; ctx.font = '800 12px -apple-system, "Microsoft YaHei", sans-serif';
      ctx.fillText('完美 ×' + perfectStreak, 31, 86);
    }
    ctx.restore();
  }

  function drawIdleHint() {
    if (state !== 'idle' || dwell) return;
    var text = cfg.mode === 'standard' && N >= 1 ? '按住蓄力 · 松开起跳 · ↓ 收手结算' : '按住蓄力 · 松开起跳';
    ctx.save(); ctx.font = '700 13px -apple-system, "Microsoft YaHei", sans-serif';
    var w = ctx.measureText(text).width + 30;
    ctx.fillStyle = 'rgba(20,34,72,0.38)'; roundRect(ctx, W / 2 - w / 2, 552, w, 31, 15.5); ctx.fill();
    ctx.fillStyle = 'rgba(255,255,255,0.94)'; ctx.textAlign = 'center'; ctx.textBaseline = 'middle';
    ctx.fillText(text, W / 2, 568);
    ctx.restore();
  }

  function drawStateChip(text, color) {
    ctx.save(); ctx.font = '700 14px -apple-system, "Microsoft YaHei", sans-serif';
    var w = ctx.measureText(text).width + 30;
    ctx.fillStyle = 'rgba(20,34,72,0.70)'; roundRect(ctx, W / 2 - w / 2, 122, w, 32, 16); ctx.fill();
    ctx.strokeStyle = color; ctx.lineWidth = 1.5; roundRect(ctx, W / 2 - w / 2, 122, w, 32, 16); ctx.stroke();
    ctx.fillStyle = '#ffffff'; ctx.textAlign = 'center'; ctx.textBaseline = 'middle'; ctx.fillText(text, W / 2, 138.5);
    ctx.restore();
  }

  function draw(now) {
    if (!ctx) return;
    drawBackdrop();
    for (var i = 0; i < platforms.length; i++) {
      if (platforms[i] === current || platforms[i] === next) drawPlatform(platforms[i]);
    }
    drawRipples(now);
    drawShadow();
    drawPawn();
    drawScorePill();
    drawFloaters(now);
    drawIdleHint();

    if (state === 'charging') {
      var q = chargeQ(now);
      drawStateChip('蓄力 ' + Math.round(q * 100) + '% · 松手起跳', q >= 1 ? '#ffd166' : '#9de8c7');
    } else if (state === 'flying') {
      drawStateChip('腾空中 · 15% 底噪', '#bfe8ff');
    } else if (state === 'landing' && landing) {
      drawStateChip((landing.perfect ? '完美！落地浪 ' : '稳稳落地 · 落地浪 ') + secText(landing.durMs / 1000) + 's', landing.perfect ? '#ffd166' : '#9de8c7');
    } else if (state === 'closing' && closing) {
      var ce = now - closing.startReal;
      drawStateChip(ce < closing.durMs ? '收官浪 · 峰值 ' + closing.peakPct + '%' : '收手余韵 · 渐隐 4 秒', '#ffd166');
    } else if (state === 'bursting' && burst) {
      var vg = ctx.createRadialGradient(W / 2, H * 0.42, 120, W / 2, H * 0.42, 380);
      vg.addColorStop(0, 'rgba(255,60,80,0)');
      vg.addColorStop(0.72, 'rgba(255,60,80,0.10)');
      vg.addColorStop(1, 'rgba(255,45,70,0.38)');
      ctx.fillStyle = vg; ctx.fillRect(0, 0, W, H);
      var left = Math.max(0, burst.rampMs + burst.Tms - (now - burst.startReal));
      drawStateChip('爆表 · 剩余 ' + secText(left / 1000) + ' 秒', '#ff6b8b');
    } else if (state === 'idle' && dwell) {
      drawStateChip('逗留浪 · 2.0 秒', '#ffd166');
    }
  }

  function fitCanvas() {
    if (!stageEl || !shellEl) return;
    var sw = stageEl.clientWidth, sh = stageEl.clientHeight;
    if (sw <= 0 || sh <= 0) return;
    var w = Math.min(sw, sh * W / H);
    shellEl.style.width = Math.max(120, Math.floor(w)) + 'px';
    shellEl.style.height = Math.max(180, Math.floor(w * H / W)) + 'px';
  }

  // ------------------------------------------------------------------ 输入
  function primaryPointerDown(e) {
    if (e.button !== undefined && e.button !== 0) return;
    if (activePointer !== null) return;
    if (state === 'idle') {
      e.preventDefault();
      activePointer = e.pointerId !== undefined ? e.pointerId : 'test';
      if (btnHold.setPointerCapture && e.pointerId !== undefined) { try { btnHold.setPointerCapture(e.pointerId); } catch (err) { /* ignore */ } }
      if (!beginCharge(nowMs(), 'button', activePointer)) activePointer = null;
    }
  }
  function canvasPointerDown(e) {
    if (e.button !== undefined && e.button !== 0) return;
    if (activePointer !== null || state !== 'idle') return;
    e.preventDefault();
    activePointer = e.pointerId !== undefined ? e.pointerId : 'canvas';
    if (canvas.setPointerCapture && e.pointerId !== undefined) { try { canvas.setPointerCapture(e.pointerId); } catch (err) { /* ignore */ } }
    if (!beginCharge(nowMs(), 'canvas', activePointer)) activePointer = null;
  }
  function pointerUp(e) {
    if (activePointer === null) return;
    if (e && e.pointerId !== undefined && activePointer !== 'test' && e.pointerId !== activePointer) return;
    var wasCharging = state === 'charging';
    activePointer = null;
    if (wasCharging) releaseJump(nowMs(), false);
  }
  function pointerCancel(e) {
    if (activePointer === null) return;
    if (e && e.pointerId !== undefined && activePointer !== 'test' && e.pointerId !== activePointer) return;
    activePointer = null;
    if (state === 'charging') cancelCharge(nowMs());
  }
  function primaryClick() {
    var now = nowMs();
    if (state === 'result') resetToIdle(now);
    // holding is handled by pointerdown/up; click alone never jumps
  }

  function handleKeyDown(e) {
    if (!e) return;
    var code = e.code || '', k = e.key || '';
    var isSpace = code === 'Space' || k === ' ' || k === 'Spacebar' || k === 'Space';
    var isDown = code === 'ArrowDown' || k === 'ArrowDown';
    var isX = k === 'x' || k === 'X';
    if (!isSpace && !isDown && !isX) return; // P / Esc 等忽略：本游戏没有暂停
    e.preventDefault();
    if (e.repeat) return;
    var now = nowMs();
    if (isX) { emergency(now); return; }
    if (isDown) { handleClose(now); return; }
    if (isSpace) {
      if (state === 'result') {
        resetToIdle(now);
        suppressSpace = true; // 结算页这一下空格只用于重开，必须松开后再按才蓄力
        activeKey = false;
        return;
      }
      if (state === 'idle' && !suppressSpace && !activeKey) {
        activeKey = true;
        if (!beginCharge(now, 'keyboard')) activeKey = false;
      }
    }
  }
  function handleKeyUp(e) {
    if (!e) return;
    var code = e.code || '', k = e.key || '';
    var isSpace = code === 'Space' || k === ' ' || k === 'Spacebar' || k === 'Space';
    if (!isSpace) return;
    suppressSpace = false;
    if (activeKey) {
      activeKey = false;
      if (state === 'charging') releaseJump(nowMs(), false);
    }
  }

  function handleCloseAction(now) { handleClose(now); }

  canvas.addEventListener('pointerdown', canvasPointerDown);
  btnHold.addEventListener('pointerdown', primaryPointerDown);
  btnHold.addEventListener('click', primaryClick);
  window.addEventListener('pointerup', pointerUp);
  window.addEventListener('pointercancel', pointerCancel);
  canvas.addEventListener('contextmenu', function (e) { e.preventDefault(); });
  btnClose.addEventListener('click', function () { handleClose(nowMs()); });
  btnEmergency.addEventListener('click', function () { emergency(nowMs()); });
  document.addEventListener('keydown', handleKeyDown);
  document.addEventListener('keyup', handleKeyUp);
  document.addEventListener('visibilitychange', function () {
    if (document.hidden && isActive()) forceStop('页面隐藏');
  });
  window.addEventListener('blur', function () {
    if (!manualMode && isActive()) forceStop('失去焦点');
  });
  window.addEventListener('resize', fitCanvas);

  // ------------------------------------------------------------------ 原生桥 / 测试接口
  function snapshot(now) {
    var vibOut = [];
    for (var i = 0; i < vibPulses.length; i++) {
      if (vibPulses[i].end > now - 30) vibOut.push({ start: vibPulses[i].start, end: vibPulses[i].end, level: vibPulses[i].level });
    }
    return {
      state: state, N: N, c: perfectStreak, mode: cfg.mode, sessionStarted: sessionStarted,
      q: state === 'charging' ? chargeQ(now) : (flight ? flight.q : 0),
      platforms: platforms.map(function (p) { return { x: p.x, width: p.width, special: p.special, dwellUsed: p.dwellUsed, dwellCancelled: p.dwellCancelled }; }),
      current: current ? { x: current.x, width: current.width, special: current.special, dwellUsed: current.dwellUsed, dwellCancelled: current.dwellCancelled } : null,
      next: next ? { x: next.x, width: next.width, special: next.special, distance: Math.abs(next.x - current.x) } : null,
      camX: camX, camTargetX: camTargetX, pawn: { x: pawn.x, rot: pawn.rot, squash: pawn.squash },
      out: { s: out.s, v: out.v, e: out.e }, lastSent: { s: lastSent.s, v: lastSent.v, e: lastSent.e },
      vibPulses: vibOut,
      charge: charge ? { startReal: charge.startReal, elapsedMs: now - charge.startReal, q: chargeQ(now) } : null,
      flight: flight ? {
        startReal: flight.startReal, durMs: flight.durMs, q: flight.q, dir: flight.dir,
        startX: flight.startX, endX: flight.endX, targetX: flight.targetX, targetWidth: flight.targetWidth,
        elapsedMs: now - flight.startReal
      } : null,
      landing: landing ? {
        startReal: landing.startReal, durMs: landing.durMs, peakPct: landing.peakPct, perfect: landing.perfect,
        N: landing.N_at, c: landing.c_at, elapsedMs: now - landing.startReal, remainingMs: landing.durMs - (now - landing.startReal)
      } : null,
      dwell: dwell ? { startReal: dwell.startReal, durMs: dwell.durMs, remainingMs: dwell.durMs - (now - dwell.startReal) } : null,
      closing: closing ? {
        startReal: closing.startReal, durMs: closing.durMs, peakPct: closing.peakPct, totalMs: closing.totalMs,
        N: closing.N_at, elapsedMs: now - closing.startReal, remainingMs: closing.totalMs - (now - closing.startReal)
      } : null,
      burst: burst ? {
        startReal: burst.startReal, elapsedMs: now - burst.startReal, rampMs: burst.rampMs, Tms: burst.Tms, tSec: burst.tSec,
        pS: burst.pS, pV: burst.pV, cElectric: burst.cElectric, electricEnabled: burst.electricEnabled,
        remainingHighMs: Math.max(0, burst.rampMs + burst.Tms - (now - burst.startReal))
      } : null,
      result: result, cfg: cfgPublic(), nativeReady: nativeReady, readyHint: readyHint,
      maxJumpDistance: jumpDistanceFor(1)
    };
  }

  window.BoboJump = {
    setReady: function (ready, message) {
      nativeReady = !!ready;
      if (typeof message === 'string' && message.length) readyHint = message;
      updateUi(nowMs());
    },
    setConfig: function (json) {
      try { cfg = normalizeCfg(typeof json === 'string' ? JSON.parse(json) : json); } catch (e) { /* ignore */ }
      updateCfgSummary();
      if (state === 'idle' && !sessionStarted && N === 0) {
        resetBoard(nowMs());
      }
      updateUi(nowMs()); draw(nowMs());
    },
    forceStop: function (reason) { forceStop(reason || '原生已强制停止'); },
    getState: function () { return snapshot(nowMs()); }
  };

  if (manualMode) {
    window.BoboJump.__test = {
      advance: function (ms) {
        var rem = ms;
        while (rem > 0) {
          var d = Math.min(10, rem);
          testClock += d; rem -= d; updateFrame(d);
        }
      },
      snapshot: function () { return snapshot(nowMs()); },
      setConfig: function (c) {
        cfg = normalizeCfg(c); updateCfgSummary();
        if (state === 'idle' && !sessionStarted && N === 0) resetBoard(nowMs());
        updateUi(nowMs()); draw(nowMs());
      },
      setReady: function (r, msg) { nativeReady = !!r; if (msg) readyHint = msg; updateUi(nowMs()); },
      beginCharge: function () { return beginCharge(nowMs(), 'test'); },
      release: function () { return releaseJump(nowMs(), false); },
      cancelCharge: function () { cancelCharge(nowMs()); },
      keyDown: function (key, repeat) { handleKeyDown({ key: key, code: key, repeat: !!repeat, preventDefault: function () {} }); },
      keyUp: function (key) { handleKeyUp({ key: key, code: key, preventDefault: function () {} }); },
      pressKey: function (key) { handleKeyDown({ key: key, code: key, repeat: false, preventDefault: function () {} }); handleKeyUp({ key: key, code: key, preventDefault: function () {} }); },
      close: function () { return handleClose(nowMs()); },
      emergency: function () { emergency(nowMs()); },
      forceStop: function (reason) { forceStop(reason); },
      forceFall: function () { if (state === 'flying') failLanding(nowMs()); },
      reset: function () { testClock = 0; resetToIdle(nowMs()); },
      setClock: function (ms) { testClock = Math.max(0, Number(ms) || 0); },
      setNC: function (n, c) {
        N = Math.max(0, Math.floor(n || 0)); perfectStreak = Math.max(0, Math.floor(c || 0));
        updateUi(nowMs()); draw(nowMs());
      },
      forceSample: function () { sampleSuction(nowMs()); sendOutput(nowMs(), true); updateUi(nowMs()); draw(nowMs()); },
      setNext: function (opts) {
        opts = opts || {};
        var dist = opts.distance !== undefined ? opts.distance : Math.abs(next.x - current.x);
        var dir = opts.direction !== undefined ? opts.direction : ((next.x >= current.x) ? 1 : -1);
        var width = opts.width !== undefined ? opts.width : next.width;
        next.x = current.x + dir * dist; next.width = width;
        if (opts.special !== undefined) next.special = !!opts.special;
        if (opts.dwellUsed !== undefined) next.dwellUsed = !!opts.dwellUsed;
        if (opts.dwellCancelled !== undefined) next.dwellCancelled = !!opts.dwellCancelled;
        camTargetX = (current.x + next.x) / 2;
        updateUi(nowMs()); draw(nowMs());
      },
      setCurrentSpecial: function (special) {
        if (!current) return;
        current.special = !!special; current.dwellUsed = !special; current.dwellCancelled = !special;
        updateUi(nowMs()); draw(nowMs());
      },
      distanceForQ: function (q) { return jumpDistanceFor(clamp(q, 0, 1)); },
      baselinePct: function (n) { return baselinePct(n); },
      closingSpec: function (n) { return closingSpecForN(n); },
      perfectSpec: function (c) { return perfectSpec(c); },
      getNow: function () { return nowMs(); },
      getPlatforms: function () { return platforms; }
    };
  }

  // ------------------------------------------------------------------ 初始化
  fitCanvas();
  resetToIdle(nowMs());
  if (!manualMode) { lastFrameReal = nowMs(); requestAnimationFrame(frame); }
})();
