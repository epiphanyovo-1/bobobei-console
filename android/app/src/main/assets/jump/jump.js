/*
 * 跳一跳《蓄力》规则引擎（父页面，规则书 v1 · 啵啵贝 Pro 适配版）
 * -----------------------------------------------------------------------------
 * 游戏内容：完整采用 tycofficial/tiaoyitiao（commit 16a52c13…）单文件原版，经
 *   iframe(upstream/index.html) 加载：Three.js 场景、原版模型/皮肤、方块/粒子、
 *   内嵌字体与音频等全部来自上游；原版主页/暂停菜单/原版结算/无敌重试由本规则层
 *   接管（规则书要求：无暂停、无冷却、摔落必按标准/硬核结算）。
 * 本文件是规则层：读取上游蓄力/落地事件 → 驱动吮吸/震动/微电流输出与规则 UI。
 *  - 蓄力：q = 上游保持时间 / 2.5s；满蓄后再按住 2.0s（总 4.5s）由 iframe 桥自动脱手。
 *  - 腾空底噪 15%×D吸（约 0.15s 内由当前值降到并保持）；普通/完美落地浪；
 *  - 标准版站立收手（收官浪+4s 余韵）；标准 N=0 试跳失败、N≥1 爆表 T=min(15,T基+N)；
 *  - 硬核版任意摔落（含 N=0）固定 T爆；爆表 250ms 落雷后 2Hz 满档、可选电流窗口、断崖归零；
 *  - 可选逗留浪（上游特殊平台 order≥13，站满 2s）与蓄力滴答，默认关闭。
 * 规则层持有全部输出边界；上游任何未列出的功能（分数倍增/商城/排行/无敌/暂停）不参与
 * N/c 判定或输出；N、c 直接取上游落地 hits 后的 jumps/combo（完美=内建 hit 1，普通=7）。
 */
(function () {
  'use strict';

  var bridge = window.AndroidGame || null;
  var manualMode = !!window.__jumpManual;
  var frameEl = document.getElementById('jumpFrame');
  var live = !manualMode && !!frameEl;

  var T_MAX_MS = 2500, AUTO_RELEASE_AT_MS = 4500;
  var SUCTION_STEP_MS = 250, AIR_BASE_PCT = 15, AIR_DROP_MS = 150;
  var AFTERGLOW_MS = 4000, LANDING_NORMAL_MS = 1200;
  var PERFECT_BASE_MS = 1500, PERFECT_STEP_MS = 200, PERFECT_CAP_MS = 2500;
  var DWELL_DELAY_MS = 2000, DWELL_WAVE_MS = 2000, BURST_RAMP_MS = 250, BURST_FALL_CAP = 15;
  var SHELL_W = 414, SHELL_H = 736;

  var DEFAULT_CFG = { dSuction: 20, pSuction: 45, dVibration: 30, pVibration: 70, cElectric: 0, electricEnabled: false, mode: 'standard', baseT: 4, burstSeconds: 10, dwellWave: false, chargeTick: false };
  var cfg = normalizeCfg(DEFAULT_CFG);

  var $ = function (id) { return document.getElementById(id); };
  var stageEl = $('jumpStage'), shellEl = $('jumpShell'), overlayEl = $('jumpOverlay'), ovTitleEl = $('jumpOvTitle'), ovSubEl = $('jumpOvSub');
  var nEl = $('jumpN'), cEl = $('jumpC'), qEl = $('jumpQ'), outEl = $('jumpOut');
  var badgeEl = $('jumpModeBadge'), cfgSummaryEl = $('jumpCfg'), statusEl = $('jumpStatus');
  var btnHold = $('btnJumpHold'), btnClose = $('btnJumpClose'), btnEmergency = $('btnJumpEmergency');

  var testClock = 0;
  var nativeReady = !bridge;
  var upstreamReady = manualMode;
  var readyHint = '';
  var lastFrameReal = 0, ambientTime = 0;
  var sessionStarted = false;

  var state = 'idle'; // idle | charging | flying | landing | closing | bursting | result
  var N = 0, perfectStreak = 0;
  var currentSpecial = false, dwellUsed = false, dwellCancelled = false;
  var charge = null, flight = null, landing = null, dwell = null, closing = null, burst = null, result = null;
  var vibPulses = [];
  var out = { s: 0, v: 0, e: 0 }, lastSent = { s: 0, v: 0, e: 0 }, lastSentReal = -1e12;
  var nextSuctionStepAt = 0, nextChargeTickAt = 0, standSince = 0;
  var activePointer = null, activeKey = false, suppressSpace = false;
  var pendingCharge = null, pendingRelease = false;
  var clickFromResultPointer = false;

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
      baseT: bt, burstSeconds: bs, dwellWave: !!raw.dwellWave, chargeTick: !!raw.chargeTick
    };
  }
  function cfgPublic() {
    return { dSuction: cfg.dSuction, pSuction: cfg.pSuction, dVibration: cfg.dVibration, pVibration: cfg.pVibration, cElectric: cfg.cElectric, electricEnabled: cfg.electricEnabled, mode: cfg.mode, baseT: cfg.baseT, burstSeconds: cfg.burstSeconds, dwellWave: cfg.dwellWave, chargeTick: cfg.chargeTick };
  }
  function readConfigFromBridge() {
    if (bridge && typeof bridge.getJumpConfig === 'function') {
      try { cfg = normalizeCfg(JSON.parse(String(bridge.getJumpConfig()))); } catch (e) { /* keep */ }
    }
    updateCfgSummary();
  }
  function updateCfgSummary() {
    if (cfgSummaryEl) {
      cfgSummaryEl.textContent = 'D吸 ' + cfg.dSuction + ' · P吸 ' + cfg.pSuction + ' · D震 ' + cfg.dVibration + ' · P震 ' + cfg.pVibration + ' · C电 ' + (cfg.electricEnabled ? cfg.cElectric : '关') + ' · ' + (cfg.mode === 'hardcore' ? '硬核 T爆' + cfg.burstSeconds + 's' : '标准 T基' + cfg.baseT + 's') + (cfg.dwellWave ? ' · 逗留浪' : '') + (cfg.chargeTick ? ' · 蓄力滴答' : '');
    }
    if (badgeEl) badgeEl.textContent = cfg.mode === 'hardcore' ? '硬核版 · T爆 ' + cfg.burstSeconds + 's' : '标准版 · T基 ' + cfg.baseT + 's';
    document.body.classList.toggle('hardcore', cfg.mode === 'hardcore');
  }

  // ------------------------------------------------------------------ 规则表
  function baselinePct(n) { if (n <= 0) return 0; if (n <= 3) return 10; if (n <= 7) return 20; if (n <= 12) return 30; return 40; }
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
  function perfectSpec(c) { return { durMs: Math.min(PERFECT_CAP_MS, PERFECT_BASE_MS + PERFECT_STEP_MS * (c - 1)), peakPct: 100 }; }
  function standardBurstT(n) { return Math.min(BURST_FALL_CAP, cfg.baseT + n); }
  // 落地浪不再是阻塞输入的状态：它作为独立效果存在，期间 state 已回到 idle，可立即蓄力/起跳/收手。
  // 但仍视为“进行中”，以便 X 紧急停止、失焦/离页等安全阀仍能中止它。
  function isActive() { return state === 'charging' || state === 'flying' || state === 'closing' || state === 'bursting' || (state === 'idle' && landing !== null); }

  // ------------------------------------------------------------------ 震动脉冲
  function addVibPulse(startMs, durMs, levelRaw, owner) { if (durMs > 0 && levelRaw > 0) vibPulses.push({ start: startMs, end: startMs + durMs, level: levelRaw, owner: owner || 'other' }); }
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
  function dwellSuctionRaw(now) { if (!dwell) return 0; return threePhase(now, dwell.startReal, dwell.durMs, dwell.startRaw, dwell.peakRaw, dwell.endRaw); }
  function chargeQ(now) { if (!charge) return 0; return clamp((now - charge.startReal) / T_MAX_MS, 0, 1); }
  function chargeSuctionRaw(now) { var b = baselineRaw(N), D = cfg.dSuction; return clamp(b + (D - b) * chargeQ(now), 0, D); }
  function flyingSuctionRaw(now) {
    if (!flight) return AIR_BASE_PCT * cfg.dSuction / 100;
    var air = AIR_BASE_PCT * cfg.dSuction / 100;
    var e = now - flight.startReal;
    if (e < AIR_DROP_MS) return flight.airFrom + (air - flight.airFrom) * smooth(clamp(e / AIR_DROP_MS, 0, 1));
    return air;
  }
  function suctionRawAt(now) {
    if (state === 'closing') return closingSuctionRaw(now);
    // 规则书吮吸优先级：爆表（单独处理）> 收官浪/余韵 > 落地浪 > 蓄力/腾空/逗留浪等 > 立足底噪。
    // 落地浪与游玩并行时仍保持最高日常优先级，直到自然结束或被新落地浪/收手/爆表接管。
    if (landing) return landingSuctionRaw(now);
    if (state === 'charging') return chargeSuctionRaw(now);
    if (state === 'flying') return flyingSuctionRaw(now);
    if (state === 'idle') { if (dwell) return dwellSuctionRaw(now); return baselineBreathRaw(now, N); }
    return 0;
  }
  function sampleSuction(now) {
    if (state === 'bursting' || state === 'result') return;
    out.s = clamp(Math.round(suctionRawAt(now)), 0, cfg.dSuction);
    nextSuctionStepAt = now + SUCTION_STEP_MS;
  }
  function burstSnapshot(now) {
    if (!burst) return { s: 0, v: 0, e: 0 };
    var e = now - burst.startReal;
    if (e < burst.rampMs) {
      var k = smooth(clamp(e / burst.rampMs, 0, 1));
      return { s: clamp(Math.round(burst.startS + (burst.pS - burst.startS) * k), 0, burst.pS), v: clamp(Math.round(burst.startV + (burst.pV - burst.startV) * k), 0, burst.pV), e: 0 };
    }
    var hp = e - burst.rampMs;
    if (hp < burst.Tms) {
      var on = (hp % 500) < 250;
      return { s: burst.pS, v: on ? burst.pV : 0, e: (burst.electricEnabled && burst.cElectric > 0 && on) ? burst.cElectric : 0 };
    }
    return { s: 0, v: 0, e: 0 };
  }
  function sendOutput(now, force) {
    var changed = out.s !== lastSent.s || out.v !== lastSent.v || out.e !== lastSent.e;
    if (force || changed) {
      if (bridge && typeof bridge.jumpOutput === 'function') {
        try { bridge.jumpOutput(out.s, out.v, out.e); } catch (e) { /* ignore */ }
      }
      lastSent = { s: out.s, v: out.v, e: out.e }; lastSentReal = now;
    }
  }
  function zeroAndStopNative(now) {
    out = { s: 0, v: 0, e: 0 }; lastSent = { s: 0, v: 0, e: 0 }; lastSentReal = now;
    if (bridge) {
      try { if (typeof bridge.jumpOutput === 'function') bridge.jumpOutput(0, 0, 0); } catch (e) { /* ignore */ }
      try { if (typeof bridge.jumpStop === 'function') bridge.jumpStop(); } catch (e) { /* ignore */ }
    }
  }

  // ------------------------------------------------------------------ 上游 iframe 通信 / 冻结
  function postToUpstream(type, payload) {
    if (!live || !frameEl || !frameEl.contentWindow) return;
    var data = payload || {};
    data.source = 'bobo-jump-rule'; data.type = type;
    try { frameEl.contentWindow.postMessage(data, '*'); } catch (e) { /* ignore */ }
  }
  function freezeUpstream() {
    pendingCharge = null; pendingRelease = false; activeKey = false; activePointer = null;
    postToUpstream('freeze');
  }
  function updateIframeInteractivity() {
    if (!live || !frameEl) return;
    // 会话已建立后（sessionStarted）即使原生把 ready 置 false（进行中禁用重新开局），也要允许本局继续输入。
    var allow = upstreamReady && (nativeReady || sessionStarted) && (state === 'idle' || state === 'charging' || state === 'flying');
    frameEl.style.pointerEvents = allow ? 'auto' : 'none';
  }

  // ------------------------------------------------------------------ 会话与上游事件
  function ensureSession(now) {
    if (!bridge || sessionStarted) return true;
    if (!nativeReady) { readyHint = '尚未就绪，请先连接啵啵贝并停止声控采集'; updateUi(now); return false; }
    var res = '跳一跳启动失败';
    try { res = String(bridge.jumpStart()); } catch (err) { res = '跳一跳启动失败：' + err; }
    if (res !== 'OK') { readyHint = res || '暂时无法开始'; updateUi(now); return false; }
    sessionStarted = true; readyHint = '';
    readConfigFromBridge();
    updateCfgSummary();
    return true;
  }

  function startRuleCharge(now, pointer, kind) {
    if (state !== 'idle') return false;
    if (currentSpecial && !dwellUsed) dwellCancelled = true;
    if (dwell) {
      dwell = null;
      vibPulses = vibPulses.filter(function (p) { return p.owner !== 'dwell' && p.owner !== 'tick'; });
    } else if (!landing) {
      vibPulses = [];
    }
    charge = { startReal: now, pointer: pointer || null, source: kind || 'pointer', autoReleased: false };
    state = 'charging';
    nextChargeTickAt = now + 250; nextSuctionStepAt = now;
    sampleSuction(now);
    out.v = vibAt(now); out.e = 0;
    sendOutput(now, true);
    updateUi(now);
    return true;
  }

  function requestBeginCharge(pointer, kind) {
    if (state !== 'idle' || pendingCharge) return false;
    if (!manualMode) {
      if (!live || !upstreamReady || (!nativeReady && !sessionStarted)) return false;
    }
    var now = nowMs();
    if (!ensureSession(now)) return false;
    readyHint = '';
    if (manualMode) return startRuleCharge(now, pointer, kind);
    pendingCharge = { pointer: pointer, kind: kind };
    pendingRelease = false;
    postToUpstream('beginCharge', { pointer: pointer });
    updateUi(now);
    return true;
  }

  function releaseRuleCharge(pointer) {
    if (state === 'charging') {
      if (manualMode) {
        var holdSec = (nowMs() - charge.startReal) / 1000;
        onUpstreamChargeEnd(holdSec, false);
        return true;
      }
      postToUpstream('releaseCharge', { pointer: pointer });
      return true;
    }
    if (state === 'idle' && pendingCharge && pendingCharge.pointer === pointer) {
      pendingRelease = true;
      return true;
    }
    return false;
  }

  function onUpstreamChargeStart() {
    if (state !== 'idle' || pendingCharge === null && activePointer !== null) return;
    var now = nowMs();
    if (!ensureSession(now)) {
      pendingCharge = null; pendingRelease = false; activeKey = false; activePointer = null;
      postToUpstream('cancelCharge');
      updateUi(now);
      return;
    }
    readyHint = '';
    var pointer = pendingCharge ? pendingCharge.pointer : null;
    var kind = pendingCharge ? pendingCharge.kind : 'canvas';
    if (!startRuleCharge(now, pointer, kind)) return;
    pendingCharge = null;
    if (pendingRelease) {
      pendingRelease = false; activeKey = false; activePointer = null;
      postToUpstream('releaseCharge', { pointer: pointer });
    } else if (kind === 'button' || kind === 'keyboard') {
      activeKey = (kind === 'keyboard');
    }
  }

  function onUpstreamChargeEnd(holdSec, auto) {
    if (state !== 'charging' || !charge) return false;
    var now = nowMs();
    var hold = (isFinite(holdSec) && holdSec >= 0) ? Number(holdSec) : Math.max(0, (now - charge.startReal) / 1000);
    var q = clamp(hold / (T_MAX_MS / 1000), 0, 1);
    var airFrom = out.s;
    flight = { startReal: now, q: q, holdSec: hold, auto: !!auto, airFrom: airFrom, elapsedMs: 0 };
    // 落地浪期间继续起跳时：保留仍在播放的落地浪震动，只清滴答并叠加弹射点。
    vibPulses = vibPulses.filter(function (p) { return p.owner !== 'tick'; });
    addVibPulse(now, 150, 0.5 * cfg.dVibration, 'eject');
    charge = null; pendingCharge = null; pendingRelease = false; activePointer = null; activeKey = false;
    state = 'flying';
    out.v = vibAt(now); out.e = 0;
    sendOutput(now, true);
    updateUi(now);
    return true;
  }

  function cancelChargeRule(now) {
    if (state !== 'charging') return;
    charge = null; activePointer = null; activeKey = false; pendingCharge = null; pendingRelease = false;
    vibPulses = vibPulses.filter(function (p) { return p.owner !== 'tick'; });
    state = 'idle'; out.v = 0; out.e = 0;
    nextSuctionStepAt = now; sampleSuction(now);
    sendOutput(now, true); updateUi(now);
  }

  function onUpstreamCancel() {
    if (state === 'charging') cancelChargeRule(nowMs());
    else if (pendingCharge) { pendingCharge = null; pendingRelease = false; updateUi(nowMs()); }
  }

  function onUpstreamRoundStart() {
    upstreamReady = true;
    lastSent = { s: 0, v: 0, e: 0 };
    updateUi(nowMs());
  }

  function onUpstreamReady() {
    upstreamReady = true;
    readyHint = '';
    postToUpstream('startRound');
    updateUi(nowMs());
  }

  function startDwell(now) {
    if (dwell || !currentSpecial || dwellUsed || dwellCancelled) return false;
    var b = baselineRaw(N);
    dwell = { startReal: now, durMs: DWELL_WAVE_MS, startRaw: b, peakRaw: cfg.dSuction, endRaw: b };
    dwellUsed = true;
    vibPulses = [];
    for (var i = 0; i < 3; i++) addVibPulse(now + i * 250, 150, 0.6 * cfg.dVibration, 'dwell');
    nextSuctionStepAt = now; sampleSuction(now);
    sendOutput(now, true); updateUi(now);
    return true;
  }

  // 落地浪自然结束：只移除它自己的震动，不打断正在进行的蓄力/腾空。兼容期间可继续游玩。
  function endLandingEffect(now) {
    if (!landing) return;
    landing = null;
    vibPulses = vibPulses.filter(function (p) { return p.owner !== 'landing'; });
    if (state === 'idle') standSince = now; // 逗留浪计时从落地浪播完、真正站定时起算
    out.v = vibAt(now); out.e = 0;
    nextSuctionStepAt = now; sampleSuction(now);
    sendOutput(now, true); updateUi(now);
  }

  function failLandingRule(now) {
    landing = null; vibPulses = []; dwell = null;
    if (cfg.mode === 'standard' && N === 0) {
      result = { type: 'cold', mode: 'standard', N: 0 };
      state = 'result';
      freezeUpstream();
      zeroAndStopNative(now); updateUi(now);
      return;
    }
    triggerBurst(now);
  }

  function onUpstreamLand(data) {
    if (state !== 'flying') return;
    var now = nowMs();
    flight = null; dwell = null;
    var hit = Number(data.hit);
    currentSpecial = Number(data.order) >= 13;
    dwellUsed = false; dwellCancelled = false;
    if (hit === 1 || hit === 7) {
      var wasPerfect = hit === 1;
      N = Math.max(0, Math.floor(Number(data.jumps) || 0));
      perfectStreak = wasPerfect ? Math.max(0, Math.floor(Number(data.combo) || 0)) : 0;
      var startRaw = AIR_BASE_PCT * cfg.dSuction / 100;
      if (wasPerfect) {
        var ps = perfectSpec(perfectStreak);
        landing = { startReal: now, durMs: ps.durMs, peakPct: ps.peakPct, perfect: true, N_at: N, c_at: perfectStreak, startRaw: startRaw, peakRaw: cfg.dSuction, endRaw: baselineRaw(N) };
        vibPulses = [];
        addVibPulse(now, 150, 0.6 * cfg.dVibration, 'landing');
        addVibPulse(now + 250, 150, 0.6 * cfg.dVibration, 'landing');
      } else {
        landing = { startReal: now, durMs: LANDING_NORMAL_MS, peakPct: 80, perfect: false, N_at: N, c_at: 0, startRaw: startRaw, peakRaw: 0.8 * cfg.dSuction, endRaw: baselineRaw(N) };
        vibPulses = [];
        addVibPulse(now, 200, 0.4 * cfg.dVibration, 'landing');
      }
      // 落地成功即回到可操作站立态；落地浪作为并行的奖励效果继续播放（期间可继续蓄力/起跳/收手）。
      state = 'idle';
      nextSuctionStepAt = now; sampleSuction(now);
      out.v = vibAt(now); out.e = 0;
      sendOutput(now, true); updateUi(now);
      return;
    }
    perfectStreak = 0;
    failLandingRule(now);
  }

  function triggerBurst(now) {
    var hard = cfg.mode === 'hardcore';
    var T = hard ? cfg.burstSeconds : standardBurstT(N);
    var could = hard ? null : closingSpecForN(N).durMs / 1000;
    var rawT = cfg.baseT + N;
    landing = null; closing = null; dwell = null; vibPulses = [];
    burst = { startReal: now, rampMs: BURST_RAMP_MS, Tms: T * 1000, tSec: T, startS: out.s, startV: out.v, pS: cfg.pSuction, pV: cfg.pVibration, cElectric: cfg.cElectric, electricEnabled: cfg.electricEnabled };
    result = { type: 'burst', mode: cfg.mode, N: N, burstSec: T, baseT: cfg.baseT, couldSealSec: could, capped: !hard && rawT > BURST_FALL_CAP };
    state = 'bursting';
    freezeUpstream();
    out = burstSnapshot(now);
    sendOutput(now, true); updateUi(now);
  }

  function endBurst(now) {
    burst = null;
    state = 'result';
    zeroAndStopNative(now); updateUi(now);
  }

  function handleClose(now) {
    if (cfg.mode !== 'standard' || state !== 'idle' || N < 1) return false;
    dwell = null; landing = null; // 收官浪优先级高于落地浪：收手会接管仍在播放的落地浪
    var spec = closingSpecForN(N);
    vibPulses = [];
    closing = { startReal: now, durMs: spec.durMs, peakPct: spec.peakPct, totalMs: spec.durMs + AFTERGLOW_MS, N_at: N, startRaw: out.s, peakRaw: spec.peakPct * cfg.dSuction / 100 };
    state = 'closing';
    freezeUpstream();
    nextSuctionStepAt = now; sampleSuction(now);
    sendOutput(now, true); updateUi(now);
    return true;
  }

  function finishClosing(now) {
    if (!closing) return;
    var durSec = closing.durMs / 1000, nAt = closing.N_at;
    closing = null; state = 'result';
    result = { type: 'close', mode: 'standard', N: nAt, waveSec: durSec };
    zeroAndStopNative(now); updateUi(now);
  }

  function emergency(now) {
    if (!isActive()) return;
    charge = null; flight = null; landing = null; dwell = null; closing = null; burst = null;
    vibPulses = []; activePointer = null; activeKey = false; suppressSpace = false; pendingCharge = null; pendingRelease = false;
    result = { type: 'abort', reason: '紧急停止（X / 红色按钮）' };
    state = 'result';
    freezeUpstream();
    zeroAndStopNative(now); updateUi(now);
  }

  function resetToIdle(now) {
    state = 'idle'; N = 0; perfectStreak = 0; charge = null; flight = null; landing = null; dwell = null; closing = null; burst = null; result = null;
    vibPulses = []; nextSuctionStepAt = 0; nextChargeTickAt = 0; activePointer = null; activeKey = false; suppressSpace = false;
    pendingCharge = null; pendingRelease = false; sessionStarted = false; readyHint = '';
    clickFromResultPointer = false;
    currentSpecial = false; dwellUsed = false; dwellCancelled = false;
    out = { s: 0, v: 0, e: 0 }; lastSent = { s: 0, v: 0, e: 0 }; lastSentReal = now;
    if (live && upstreamReady) postToUpstream('startRound');
    updateCfgSummary(); updateUi(now);
  }

  function forceStop(reason) {
    var now = nowMs();
    if (isActive()) {
      charge = null; flight = null; landing = null; dwell = null; closing = null; burst = null;
      vibPulses = []; activePointer = null; activeKey = false; suppressSpace = false; pendingCharge = null; pendingRelease = false;
      result = { type: 'abort', reason: reason || '原生已强制停止' };
      state = 'result';
      freezeUpstream();
      zeroAndStopNative(now); updateUi(now);
    } else {
      resetToIdle(now);
    }
  }

  // ------------------------------------------------------------------ 主循环
  function updateFrame(dtMs) {
    var now = nowMs();
    var dt = clamp(dtMs / 1000, 0, 0.05);
    ambientTime += dt;
    pruneVib(now);
    // 落地浪是并行效果：自然到点即结束；持续期间按 250ms 采样，吮吸优先级高于蓄力/腾空。
    if (landing && now - landing.startReal >= landing.durMs) endLandingEffect(now);
    if (landing && now >= nextSuctionStepAt) sampleSuction(now);
    if (state === 'idle') {
      if (dwell) {
        if (now - dwell.startReal >= dwell.durMs) { dwell = null; nextSuctionStepAt = now; sampleSuction(now); sendOutput(now, true); }
        else if (now >= nextSuctionStepAt) sampleSuction(now);
      } else if (!landing) {
        if (cfg.dwellWave && currentSpecial && !dwellUsed && !dwellCancelled && now - standSince >= DWELL_DELAY_MS) startDwell(now);
        else if (now >= nextSuctionStepAt) sampleSuction(now);
      }
      out.v = vibAt(now); out.e = 0;
    } else if (state === 'charging') {
      var elapsed = now - charge.startReal;
      var q = clamp(elapsed / T_MAX_MS, 0, 1);
      charge.q = q; charge.elapsed = elapsed;
      if (cfg.chargeTick) {
        var guard = 0;
        while (nextChargeTickAt <= now && nextChargeTickAt - charge.startReal < AUTO_RELEASE_AT_MS && guard++ < 40) {
          var tt = nextChargeTickAt, qt = clamp((tt - charge.startReal) / T_MAX_MS, 0, 1);
          addVibPulse(tt, 80, (0.20 + 0.30 * qt) * cfg.dVibration, 'tick');
          nextChargeTickAt += 250;
        }
      }
      if (!landing && now >= nextSuctionStepAt) {
        sampleSuction(now);
        var baseStep = charge.startReal + SUCTION_STEP_MS * Math.floor(elapsed / SUCTION_STEP_MS + 1e-9) + SUCTION_STEP_MS;
        nextSuctionStepAt = Math.max(baseStep, now + 5);
      }
      out.v = vibAt(now); out.e = 0;
    } else if (state === 'flying') {
      if (!landing) out.s = clamp(Math.round(flyingSuctionRaw(now)), 0, cfg.dSuction);
      out.v = vibAt(now); out.e = 0;
      if (flight) flight.elapsedMs = now - flight.startReal;
    } else if (state === 'closing') {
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
    updateUi(now);
  }

  function frame() {
    if (manualMode) return;
    var now = nowMs();
    var dt = Math.min(50, Math.max(0, now - lastFrameReal));
    lastFrameReal = now;
    updateFrame(dt);
    requestAnimationFrame(frame);
  }

  // ------------------------------------------------------------------ UI
  function resultTitle(r) {
    if (r.type === 'close') return '收手成功';
    if (r.type === 'cold') return '试跳失败';
    if (r.type === 'burst') return r.mode === 'hardcore' ? '硬核版 · 爆表归零' : '爆表 · 已归零';
    return '已中止';
  }
  function resultText(r) {
    if (r.type === 'close') return '标准版 · 连续落地 ' + r.N + ' 次 · 收手成功 · 收官浪 ' + secText(r.waveSec) + ' 秒';
    if (r.type === 'cold') return '标准版 · 试跳失败 · 未成功落地 · 未触发爆表';
    if (r.type === 'burst') {
      if (r.mode === 'standard') {
        var part = r.baseT + ' + ' + r.N + ' = ' + r.burstSec + ' 秒' + (r.capped ? '（封顶）' : '');
        return '标准版 · 连续落地 ' + r.N + ' 次 · 本可收手：' + secText(r.couldSealSec) + ' 秒 → 实际兑现：0；爆表：' + part + ' · 已归零，可立即再来一局';
      }
      return '硬核版 · 连续落地 ' + r.N + ' 次 · 爆表：' + r.burstSec + ' 秒 · 已归零，可立即再来一局';
    }
    return '已中止 · ' + (r.reason || '中止') + '\n三通道已立即归零，不计成绩、不进入奖励或惩罚。';
  }
  function updateUi(now) {
    var qNow = state === 'charging' ? chargeQ(now) : 0;
    nEl.textContent = String(N); cEl.textContent = String(perfectStreak); qEl.textContent = Math.round(qNow * 100) + '%';
    outEl.textContent = out.s + ' / ' + out.v + ' / ' + out.e;
    updateCfgSummary();
    // 失败/爆表结算画面在失败瞬间立刻出现（爆表惩罚仍在后台继续执行）；收手/中止照常在 result 显示。
    var showOverlay = (state === 'result' || state === 'bursting') && !!result;
    overlayEl.classList.toggle('hidden', !showOverlay);
    if (showOverlay) {
      var t = resultTitle(result), s = resultText(result);
      if (ovTitleEl.textContent !== t) ovTitleEl.textContent = t;
      if (ovSubEl.textContent !== s) ovSubEl.textContent = s;
    }
    var holdLabel = '按住蓄力（空格）', holdDisabledLook = false;
    if (state === 'idle') holdLabel = '按住蓄力（空格）';
    else if (state === 'charging') holdLabel = '松手起跳…';
    else if (state === 'flying') { holdLabel = '腾空中…'; holdDisabledLook = true; }
    else if (state === 'closing') { holdLabel = '收手结算中…'; holdDisabledLook = true; }
    else if (state === 'bursting') { holdLabel = '爆表中…'; holdDisabledLook = true; }
    else if (state === 'result') holdLabel = '再来一局（空格）';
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
      } else if (landing) {
        stat = (landing.perfect ? '完美落地' : '普通落地') + ' · 落地浪 ' + secText(landing.durMs / 1000) + ' 秒 / 峰值 ' + landing.peakPct + '% · 剩余 ' + secText(Math.max(0, landing.durMs - (now - landing.startReal)) / 1000) + ' 秒 · 已可继续蓄力/起跳/收手';
      } else if (!nativeReady && !sessionStarted) {
        stat = readyHint || '等待蓝牙连接就绪…';
      } else if (!upstreamReady) {
        stat = '正在加载原版游戏内容（Three.js / 内嵌素材）…';
      } else {
        stat = readyHint || ((sessionStarted ? '站立待机' : '待机') + ' · 按住画面 / 空格 / 按钮蓄力，松开起跳' + (cfg.mode === 'standard' && N >= 1 ? ' · ↓ / 收手可结算' : (cfg.mode === 'hardcore' ? ' · 硬核版：摔落必爆表' : '')));
      }
    } else if (state === 'charging') {
      stat = '蓄力中 · q=' + Math.round(qNow * 100) + '% · 松手起跳' + (qNow >= 1 ? ' · 满蓄后继续按住 ' + Math.max(0, secText((AUTO_RELEASE_AT_MS - (now - charge.startReal)) / 1000)) + ' 秒将自动脱手' : ' · 满蓄需 2.5 秒');
    } else if (state === 'flying') {
      stat = landing ? '腾空中 · 上一记落地浪仍在播放（吮吸按优先级继续落地浪） · 等待落地判定' : '腾空中 · 输入无效 · 吮吸降至 15%×D吸并保持 · 等待落地判定';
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
    updateIframeInteractivity();
  }

  // ------------------------------------------------------------------ 输入
  function canonical(e) {
    if (!e) return '';
    var code = e.code || '', k = e.key || '';
    if (code === 'Space' || k === ' ' || k === 'Spacebar' || k === 'Space') return 'Space';
    if (code === 'ArrowDown' || k === 'ArrowDown') return 'ArrowDown';
    if (code === 'KeyX' || k === 'x' || k === 'X') return 'KeyX';
    if (code === 'Escape' || k === 'Escape' || k === 'Esc') return 'Escape';
    if (code === 'KeyP' || k === 'p' || k === 'P') return 'KeyP';
    return '';
  }
  function handleKeyDown(e) {
    var code = canonical(e);
    if (!code || code === 'Escape' || code === 'KeyP') return;
    if (e.preventDefault) e.preventDefault();
    if (e.repeat) return;
    var now = nowMs();
    if (code === 'KeyX') { emergency(now); return; }
    if (code === 'ArrowDown') { handleClose(now); return; }
    if (code === 'Space') {
      if (state === 'result') { resetToIdle(now); suppressSpace = true; activeKey = false; return; }
      if (state === 'idle' && !suppressSpace && !activeKey && !pendingCharge && activePointer === null) {
        activeKey = true;
        if (!requestBeginCharge('ruleSpace', 'keyboard')) activeKey = false;
      }
    }
  }
  function handleKeyUp(e) {
    var code = canonical(e);
    if (code !== 'Space') return;
    if (e.preventDefault) e.preventDefault();
    suppressSpace = false;
    if (activeKey) {
      activeKey = false;
      releaseRuleCharge('ruleSpace');
    }
  }
  function handleUpstreamKey(data) {
    if (!data) return;
    if (data.action === 'down') handleKeyDown({ code: data.code, key: data.key, repeat: !!data.repeat, preventDefault: function () {} });
    else if (data.action === 'up') handleKeyUp({ code: data.code, key: data.key, preventDefault: function () {} });
  }
  function primaryPointerDown(e) {
    if (e.button !== undefined && e.button !== 0) return;
    if (state === 'result') { clickFromResultPointer = true; return; }
    clickFromResultPointer = false;
    if (activePointer !== null || state !== 'idle' || pendingCharge) return;
    e.preventDefault();
    activePointer = e.pointerId !== undefined ? e.pointerId : 'test';
    if (btnHold.setPointerCapture && e.pointerId !== undefined) { try { btnHold.setPointerCapture(e.pointerId); } catch (err) { /* ignore */ } }
    if (!requestBeginCharge('ruleBtn', 'button')) activePointer = null;
  }
  function pointerUp(e) {
    if (activePointer === null) return;
    if (e && e.pointerId !== undefined && activePointer !== 'test' && e.pointerId !== activePointer) return;
    activePointer = null;
    if (state === 'charging' && charge && charge.pointer === 'ruleBtn') releaseRuleCharge('ruleBtn');
    else if (state === 'idle' && pendingCharge && pendingCharge.pointer === 'ruleBtn') pendingRelease = true;
  }
  function pointerCancel(e) {
    if (activePointer === null) return;
    if (e && e.pointerId !== undefined && activePointer !== 'test' && e.pointerId !== activePointer) return;
    activePointer = null;
    if (state === 'charging' && charge && charge.pointer === 'ruleBtn') { if (manualMode) cancelChargeRule(nowMs()); else postToUpstream('cancelCharge'); }
    else if (state === 'idle' && pendingCharge) { pendingCharge = null; pendingRelease = false; if (live) postToUpstream('cancelCharge'); }
  }
  function primaryClick(ev) {
    var now = nowMs();
    if (state === 'result' && (clickFromResultPointer || (ev && ev.detail === 0))) {
      clickFromResultPointer = false;
      resetToIdle(now);
      return;
    }
    clickFromResultPointer = false;
    // 按住蓄力在 pointerdown/up 中处理，click 本身不触发蓄力
  }
  function handleCloseAction(now) { return handleClose(now); }

  btnHold.addEventListener('pointerdown', primaryPointerDown);
  btnHold.addEventListener('click', primaryClick);
  window.addEventListener('pointerup', pointerUp);
  window.addEventListener('pointercancel', pointerCancel);
  btnClose.addEventListener('click', function () { handleClose(nowMs()); });
  btnEmergency.addEventListener('click', function () { emergency(nowMs()); });
  document.addEventListener('keydown', handleKeyDown);
  document.addEventListener('keyup', handleKeyUp);
  document.addEventListener('visibilitychange', function () {
    if (document.hidden && isActive()) forceStop('页面隐藏');
  });
  window.addEventListener('blur', function () {
    if (manualMode) return;
    setTimeout(function () {
      if (document.hidden || !document.hasFocus()) { if (isActive()) forceStop('失去焦点'); }
    }, 30);
  });
  window.addEventListener('resize', fitCanvas);

  if (live) {
    window.addEventListener('message', function (ev) {
      if (!frameEl || ev.source !== frameEl.contentWindow) return;
      var d = ev.data || {};
      if (d.source !== 'bobo-jump-upstream') return;
      switch (d.type) {
        case 'ready': onUpstreamReady(); break;
        case 'roundStart': onUpstreamRoundStart(); break;
        case 'chargeStart': onUpstreamChargeStart(); break;
        case 'chargeEnd': onUpstreamChargeEnd(d.hold, d.auto); break;
        case 'cancel': onUpstreamCancel(); break;
        case 'land': onUpstreamLand(d); break;
        case 'key': handleUpstreamKey(d); break;
        case 'rejected':
          if (d.action === 'beginCharge') { pendingCharge = null; pendingRelease = false; activeKey = false; activePointer = null; updateUi(nowMs()); }
          else if (d.action === 'releaseCharge') { pendingCharge = null; pendingRelease = false; }
          break;
      }
    });
  }

  // ------------------------------------------------------------------ 原生桥 / 测试接口
  function snapshot(now) {
    var vibOut = [];
    for (var i = 0; i < vibPulses.length; i++) if (vibPulses[i].end > now - 30) vibOut.push({ start: vibPulses[i].start, end: vibPulses[i].end, level: vibPulses[i].level });
    return {
      state: state, N: N, c: perfectStreak, mode: cfg.mode, sessionStarted: sessionStarted,
      q: state === 'charging' ? chargeQ(now) : (flight ? flight.q : 0),
      out: { s: out.s, v: out.v, e: out.e }, lastSent: { s: lastSent.s, v: lastSent.v, e: lastSent.e }, vibPulses: vibOut,
      charge: charge ? { startReal: charge.startReal, elapsedMs: now - charge.startReal, q: chargeQ(now), pointer: charge.pointer, source: charge.source } : null,
      flight: flight ? { startReal: flight.startReal, q: flight.q, holdSec: flight.holdSec, auto: flight.auto, airFrom: flight.airFrom, elapsedMs: now - flight.startReal } : null,
      landing: landing ? { startReal: landing.startReal, durMs: landing.durMs, peakPct: landing.peakPct, perfect: landing.perfect, N: landing.N_at, c: landing.c_at, elapsedMs: now - landing.startReal, remainingMs: landing.durMs - (now - landing.startReal) } : null,
      dwell: dwell ? { startReal: dwell.startReal, durMs: dwell.durMs, remainingMs: dwell.durMs - (now - dwell.startReal) } : null,
      closing: closing ? { startReal: closing.startReal, durMs: closing.durMs, peakPct: closing.peakPct, totalMs: closing.totalMs, N: closing.N_at, elapsedMs: now - closing.startReal, remainingMs: closing.totalMs - (now - closing.startReal) } : null,
      burst: burst ? { startReal: burst.startReal, elapsedMs: now - burst.startReal, rampMs: burst.rampMs, Tms: burst.Tms, tSec: burst.tSec, pS: burst.pS, pV: burst.pV, cElectric: burst.cElectric, electricEnabled: burst.electricEnabled, remainingHighMs: Math.max(0, burst.rampMs + burst.Tms - (now - burst.startReal)) } : null,
      result: result, cfg: cfgPublic(), nativeReady: nativeReady, upstreamReady: upstreamReady, readyHint: readyHint,
      currentSpecial: currentSpecial, dwellUsed: dwellUsed, dwellCancelled: dwellCancelled, pendingCharge: pendingCharge, pendingRelease: pendingRelease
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
      updateCfgSummary(); updateUi(nowMs());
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
          testClock += d; rem -= d;
          if (state === 'charging' && charge && testClock - charge.startReal >= AUTO_RELEASE_AT_MS) onUpstreamChargeEnd(4.5, true);
          updateFrame(d);
        }
      },
      snapshot: function () { return snapshot(nowMs()); },
      setConfig: function (c) { cfg = normalizeCfg(c); updateCfgSummary(); updateUi(nowMs()); },
      setReady: function (r, msg) { nativeReady = !!r; readyHint = msg || ''; updateUi(nowMs()); },
      setClock: function (ms) { testClock = Math.max(0, Number(ms) || 0); },
      getNow: function () { return nowMs(); },
      beginCharge: function () {
        if (state !== 'idle') return false;
        if (!manualMode) return false;
        if (!ensureSession(nowMs())) return false;
        readyHint = '';
        return startRuleCharge(nowMs(), 'test', 'test');
      },
      release: function (holdSec) {
        if (state !== 'charging') return false;
        var hold = holdSec !== undefined ? Number(holdSec) : Math.max(0, (nowMs() - charge.startReal) / 1000);
        return onUpstreamChargeEnd(hold, false);
      },
      cancelCharge: function () { cancelChargeRule(nowMs()); },
      /** 模拟上游落地事件：hit 1=完美正中，7=普通成功，其余=摔落（含 2=落回原平台） */
      land: function (hit, opts) {
        if (state !== 'flying') return false;
        opts = opts || {};
        var h = Number(hit);
        var newN = N, newC = perfectStreak;
        if (h === 1 || h === 7) { newN = N + 1; newC = h === 1 ? perfectStreak + 1 : 0; }
        onUpstreamLand({ hit: h, jumps: opts.jumps !== undefined ? opts.jumps : newN, combo: opts.combo !== undefined ? opts.combo : newC, order: opts.order !== undefined ? opts.order : (currentSpecial ? 13 : 0) });
        return true;
      },
      forceFall: function () { return this.land(0); },
      keyDown: function (key, repeat) { handleKeyDown({ key: key, code: key, repeat: !!repeat, preventDefault: function () {} }); },
      keyUp: function (key) { handleKeyUp({ key: key, code: key, preventDefault: function () {} }); },
      pressKey: function (key) { handleKeyDown({ key: key, code: key, repeat: false, preventDefault: function () {} }); handleKeyUp({ key: key, code: key, preventDefault: function () {} }); },
      close: function () { return handleClose(nowMs()); },
      emergency: function () { emergency(nowMs()); },
      forceStop: function (reason) { forceStop(reason); },
      reset: function () { testClock = 0; resetToIdle(nowMs()); },
      setNC: function (n, c) { N = Math.max(0, Math.floor(n || 0)); perfectStreak = Math.max(0, Math.floor(c || 0)); updateUi(nowMs()); },
      setCurrentSpecial: function (special) {
        currentSpecial = !!special; dwellUsed = !currentSpecial; dwellCancelled = !currentSpecial; dwell = null; standSince = nowMs();
        updateUi(nowMs());
      },
      forceSample: function () { sampleSuction(nowMs()); sendOutput(nowMs(), true); updateUi(nowMs()); },
      baselinePct: function (n) { return baselinePct(n); },
      closingSpec: function (n) { return closingSpecForN(n); },
      perfectSpec: function (c) { return perfectSpec(c); }
    };
  }

  // ------------------------------------------------------------------ 初始化
  function fitCanvas() {
    if (!stageEl || !shellEl) return;
    var sw = stageEl.clientWidth, sh = stageEl.clientHeight;
    if (sw <= 0 || sh <= 0) return;
    var w = sh * SHELL_W / SHELL_H, h = sh;
    if (w > sw) { w = sw; h = w * SHELL_H / SHELL_W; }
    shellEl.style.width = Math.max(140, Math.floor(w)) + 'px';
    shellEl.style.height = Math.max(249, Math.floor(h)) + 'px';
  }
  fitCanvas();
  resetToIdle(nowMs());
  if (!manualMode) { lastFrameReal = nowMs(); requestAnimationFrame(frame); }
})();
