/*
 * 扑翅 · 高度驱动（规则书 v1 · 啵啵贝 Pro 适配版）
 * -----------------------------------------------------------------------------
 * Adapted from AMRITO-KUNDU/Flappy-bird (MIT, Copyright (c) 2026).
 * Upstream: https://github.com/AMRITO-KUNDU/Flappy-bird
 * Commit:   a72bc3178108920da3a5c6d61a4ea2a773b4ddd6
 * Reused: gravity/jump/bird rotation, pipe spawn/move/collision idea, canvas
 * scene palette and bird/pipe/ground drawing concepts (see UPSTREAM.txt).
 * Rewritten for 啵啵贝 Pro: 标准版/硬核版、木桩待机、收翅滑翔与落地浪/余韵、
 * 高度→吮吸（0.4s 指数平滑、250ms 步进）、振翅/穿管/逢五三连点、穿云浪、
 * 爆表 2Hz 重击 + 可选电流窗口、原生桥 AndroidGame.flapStart/flapOutput/flapStop。
 *
 * 实现约定（规则书未逐项指定处）：
 *  - 物理：逻辑画布 400×600，可飞区域顶 0、地面线 500；重力 1500px/s²、
 *    扑翅冲量 -410px/s、最大下落 560px/s、管道速度 150px/s、缝隙 150px、
 *    管宽 58、管距 225px、首管 x=490。手感参数不改变输出/结算规则。
 *  - 高度底噪只在起飞/穿云/收翅/触地等重要时刻立即采样，其余每 250ms 采样一次。
 *  - 穿云浪 1.0s：以当前高度底噪为底，按 sin(πp) 抬到触发时锁定的峰值
 *    min(D吸, 触发时底噪+20%×D吸)，再回落；峰值可被鸟继续上升后的当前底噪超过。
 *  - 落地浪：20% 缓升至峰值 → 55% 峰值平台 → 25% 缓落至 15%×D吸；随后
 *    4s 余韵：15%×D吸×(1-p)×(0.9+0.1·sin(2πt/4s))。
 *  - 爆表落雷 250ms 内用 smooth 曲线从触发时吮吸/震动升到 P吸/P震；
 *    满档阶段吮吸恒 P吸，震动 2Hz（250ms 开 / 250ms 关），电流与“开”窗口同步。
 *  - 震动脉冲按幅度求和后截断到 D震（多击重叠时体现“总输出被 D震 截断”）。
 *  - 首次起飞把 a_s 初始化为当前木桩高度对应比例，避免从 0 虚假爬升。
 *  - 待机/结算不启动原生会话；第一次扑翅才 flapStart，进入结算页时 zero+flapStop。
 *  - 可选本地最高成绩未实现（规则书写“可选项”）。
 */
(function () {
  'use strict';

  var bridge = window.AndroidGame || null;
  var GW = 400, GH = 600;
  var CEILING_Y = 0, GROUND_Y = 500, GROUND_H = GH - GROUND_Y;
  var BIRD_X = 98, BIRD_R = 14, HIT_R = 11;
  var STUMP_X = 98, STUMP_TOP_Y = 410, STUMP_W = 50;

  // 手感物理（逻辑像素 / 秒）
  var GRAVITY = 1500, FLAP_V = -410, MAX_FALL = 560;
  var GLIDE_GRAVITY = 900, GLIDE_MAX_FALL = 300;
  var PIPE_W = 58, PIPE_GAP = 150, PIPE_SPEED = 150, PIPE_SPACING = 225;
  var FIRST_PIPE_X = GW + 90, PIPE_MARGIN = 64;

  var TAU_S = 0.4;
  var SUCTION_STEP_MS = 250;
  var CLOUD_WAVE_MS = 1000;
  var BURST_RAMP_MS = 250;
  var AFTERGLOW_MS = 4000;
  var LANDING_FALL_PCT = 15;

  var DEFAULT_CFG = {
    dSuction: 20, pSuction: 45, dVibration: 30, pVibration: 70,
    cElectric: 0, electricEnabled: false, mode: 'standard', burstSeconds: 10
  };
  var cfg = normalizeCfg(DEFAULT_CFG);

  var $ = function (id) { return document.getElementById(id); };
  var canvas = $('flapCanvas');
  var ctx = canvas.getContext('2d');
  var stageEl = $('flapStage');
  var shellEl = $('flapShell');
  var overlayEl = $('flapOverlay'), ovTitleEl = $('flapOvTitle'), ovSubEl = $('flapOvSub');
  var nEl = $('flapN'), heightEl = $('flapHeight'), outEl = $('flapOut'), modeStatEl = $('flapMode');
  var modeBadgeEl = $('flapModeBadge'), cfgSummaryEl = $('flapCfg'), statusEl = $('flapStatus');
  var btnFlap = $('btnFlap'), btnGlide = $('btnFlapGlide'), btnEmergency = $('btnFlapEmergency');

  var manualMode = !!window.__flapManual;
  var testClock = 0;
  var nativeReady = !bridge;
  var readyHint = '';
  var lastFrameReal = 0;

  var state = 'idle'; // idle | flying | gliding | landing | bursting | result
  var N = 0;
  var bird = { x: BIRD_X, y: STUMP_TOP_Y - BIRD_R - 1, vy: 0, rotation: 0 };
  var pipes = [];
  var aS = 0;
  var nextSuctionStepAt = 0;
  var cloudWave = null;
  var vibPulses = [];
  var landing = null;
  var burst = null;
  var result = null;
  var out = { s: 0, v: 0, e: 0 };
  var lastSent = { s: 0, v: 0, e: 0 };
  var lastSentReal = -1e12;

  var ambientTime = 0, groundScroll = 0, wingPhase = 0, flightTime = 0;
  var clouds = [], puffs = [];

  function nowMs() { return manualMode ? testClock : performance.now(); }
  function clamp(x, lo, hi) { if (!isFinite(x)) return lo; return Math.min(hi, Math.max(lo, x)); }
  function smooth(x) { x = clamp(x, 0, 1); return x * x * (3 - 2 * x); }
  function secText(x) { return Number(x).toFixed(1); }
  function ceilSec(ms) { return Math.max(0, Math.ceil(ms / 1000)); }

  function normalizeCfg(raw) {
    raw = raw || {};
    var ds = Math.round(clamp(parseFloat(raw.dSuction), 1, 100)); if (!isFinite(ds)) ds = DEFAULT_CFG.dSuction;
    var ps = Math.round(clamp(parseFloat(raw.pSuction), ds, 100)); if (!isFinite(ps)) ps = Math.max(ds, DEFAULT_CFG.pSuction);
    var dv = Math.round(clamp(parseFloat(raw.dVibration), 1, 100)); if (!isFinite(dv)) dv = DEFAULT_CFG.dVibration;
    var pv = Math.round(clamp(parseFloat(raw.pVibration), dv, 100)); if (!isFinite(pv)) pv = Math.max(dv, DEFAULT_CFG.pVibration);
    var ce = Math.round(clamp(parseFloat(raw.cElectric), 0, 100)); if (!isFinite(ce)) ce = 0;
    var bs = Math.round(clamp(parseFloat(raw.burstSeconds), 1, 120)); if (!isFinite(bs)) bs = DEFAULT_CFG.burstSeconds;
    return {
      dSuction: ds, pSuction: ps, dVibration: dv, pVibration: pv, cElectric: ce,
      electricEnabled: !!raw.electricEnabled,
      mode: raw.mode === 'hardcore' ? 'hardcore' : 'standard',
      burstSeconds: bs
    };
  }
  function cfgPublic() {
    return {
      dSuction: cfg.dSuction, pSuction: cfg.pSuction, dVibration: cfg.dVibration, pVibration: cfg.pVibration,
      cElectric: cfg.cElectric, electricEnabled: cfg.electricEnabled, mode: cfg.mode, burstSeconds: cfg.burstSeconds
    };
  }
  function readConfigFromBridge() {
    if (bridge && typeof bridge.getFlapConfig === 'function') {
      try { cfg = normalizeCfg(JSON.parse(String(bridge.getFlapConfig()))); } catch (e) { /* keep */ }
    }
    updateCfgSummary();
  }
  function updateCfgSummary() {
    if (cfgSummaryEl) {
      cfgSummaryEl.textContent = 'D吸 ' + cfg.dSuction + ' · P吸 ' + cfg.pSuction +
        ' · D震 ' + cfg.dVibration + ' · P震 ' + cfg.pVibration +
        ' · C电 ' + (cfg.electricEnabled ? cfg.cElectric : '关') +
        ' · ' + (cfg.mode === 'hardcore' ? '硬核 T爆' + cfg.burstSeconds + 's' : '标准');
    }
    if (modeBadgeEl) modeBadgeEl.textContent = cfg.mode === 'hardcore' ? '硬核版 · T爆 ' + cfg.burstSeconds + 's' : '标准版';
    document.body.classList.toggle('hardcore', cfg.mode === 'hardcore');
  }

  // ------------------------------------------------------------------ 规则小工具
  function heightRatioAt(y) { return clamp((GROUND_Y - y) / (GROUND_Y - CEILING_Y), 0, 1); }
  function landingSpecFor(n) {
    if (n <= 1) return { durMs: 1000, peakPct: 50 };
    if (n <= 4) return { durMs: 2000, peakPct: 70 };
    if (n <= 8) return { durMs: 3000, peakPct: 85 };
    if (n <= 12) return { durMs: 4500, peakPct: 100 };
    return { durMs: 6000, peakPct: 100 };
  }
  function standardBurstForN(n) { return Math.min(15, 4 + n); }
  function isActive() { return state === 'flying' || state === 'gliding' || state === 'landing' || state === 'bursting'; }

  // ------------------------------------------------------------------ 震动脉冲
  function addVibPulse(startMs, durMs, levelRaw) {
    if (durMs > 0 && levelRaw > 0) vibPulses.push({ start: startMs, end: startMs + durMs, level: levelRaw });
  }
  function addFlapPulse(now) { addVibPulse(now, 120, 0.35 * cfg.dVibration); }
  function addPassSequence(now, taps) {
    var level = 0.5 * cfg.dVibration;
    for (var i = 0; i < taps; i++) addVibPulse(now + i * 220, 120, level); // 120ms on + 100ms gap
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

  // ------------------------------------------------------------------ 吮吸计算
  function landingSuctionRaw(now) {
    if (!landing) return 0;
    var e = now - landing.startReal;
    var peak = landing.peakPct * cfg.dSuction / 100;
    var end = LANDING_FALL_PCT * cfg.dSuction / 100;
    if (e < landing.durMs) {
      var p = clamp(e / landing.durMs, 0, 1);
      if (p < 0.2) return peak * smooth(p / 0.2);
      if (p < 0.75) return peak;
      return peak + (end - peak) * smooth((p - 0.75) / 0.25);
    }
    var aft = e - landing.durMs;
    if (aft >= AFTERGLOW_MS) return 0;
    var pp = clamp(aft / AFTERGLOW_MS, 0, 1);
    return 0.15 * cfg.dSuction * (1 - pp) * (0.9 + 0.1 * Math.sin(2 * Math.PI * aft / AFTERGLOW_MS));
  }
  function suctionRawAt(now) {
    if (state === 'landing') return landingSuctionRaw(now);
    if (state === 'flying' || state === 'gliding') {
      var base = aS * cfg.dSuction;
      if (state === 'flying' && cloudWave) {
        var e = now - cloudWave.startReal;
        if (e >= 0 && e < cloudWave.durMs) {
          var p = e / cloudWave.durMs;
          var extra = Math.max(0, cloudWave.peakRaw - base);
          return clamp(base + extra * Math.sin(Math.PI * p), 0, cfg.dSuction);
        }
      }
      return clamp(base, 0, cfg.dSuction);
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
      if (bridge && typeof bridge.flapOutput === 'function') {
        try { bridge.flapOutput(out.s, out.v, out.e); } catch (e) { /* ignore */ }
      }
      lastSent = { s: out.s, v: out.v, e: out.e };
      lastSentReal = now;
    }
  }
  function zeroAndStopNative(now) {
    out = { s: 0, v: 0, e: 0 };
    lastSent = { s: 0, v: 0, e: 0 };
    lastSentReal = now;
    if (bridge) {
      try { if (typeof bridge.flapOutput === 'function') bridge.flapOutput(0, 0, 0); } catch (e) { /* ignore */ }
      try { if (typeof bridge.flapStop === 'function') bridge.flapStop(); } catch (e) { /* ignore */ }
    }
  }

  // ------------------------------------------------------------------ 场景与物理
  function makePipe(x) {
    var min = PIPE_MARGIN, max = GROUND_Y - PIPE_GAP - PIPE_MARGIN;
    var topH = min + Math.random() * Math.max(1, max - min);
    return { x: x, topH: topH, passed: false };
  }
  function ensurePipeAhead() {
    var guard = 0;
    while (guard++ < 20) {
      var last = pipes[pipes.length - 1];
      if (last && last.x > GW - PIPE_SPACING) break;
      var nx = last ? last.x + PIPE_SPACING : FIRST_PIPE_X;
      pipes.push(makePipe(nx));
    }
  }
  function initAmbient() {
    clouds = [];
    for (var i = 0; i < 6; i++) {
      clouds.push({ x: Math.random() * (GW + 100), y: 50 + Math.random() * 180, s: 0.55 + Math.random() * 0.75, v: 4 + Math.random() * 6 });
    }
  }
  function spawnFlapPuffs() {
    for (var i = 0; i < 5; i++) {
      puffs.push({
        x: bird.x - 12, y: bird.y + 8 + (Math.random() - 0.5) * 8,
        vx: -25 - Math.random() * 35, vy: 12 + Math.random() * 28,
        life: 0.32 + Math.random() * 0.16, age: 0, r: 3 + Math.random() * 2.5
      });
    }
  }
  function updateRotation(dtSec, glide) {
    var target = glide ? 0.72 : clamp(bird.vy / MAX_FALL * 1.25, -0.48, 1.15);
    var rate = glide ? 9 : (bird.vy < 0 ? 14 : 6.5);
    bird.rotation += (target - bird.rotation) * Math.min(1, dtSec * rate);
  }
  function circleRectHit(cx, cy, r, rx, ry, rw, rh) {
    if (rw <= 0 || rh <= 0) return false;
    var nx = clamp(cx, rx, rx + rw), ny = clamp(cy, ry, ry + rh);
    var dx = cx - nx, dy = cy - ny;
    return dx * dx + dy * dy < r * r;
  }
  function hitsPipe(pipe) {
    return circleRectHit(bird.x, bird.y, HIT_R, pipe.x, -1000, PIPE_W, pipe.topH + 1000) ||
      circleRectHit(bird.x, bird.y, HIT_R, pipe.x, pipe.topH + PIPE_GAP, PIPE_W, GROUND_Y - pipe.topH - PIPE_GAP);
  }

  function updateAmbient(dtSec) {
    ambientTime += dtSec;
    var groundSpeed = state === 'flying' || state === 'gliding' ? PIPE_SPEED : (state === 'idle' ? 28 : 0);
    groundScroll = (groundScroll + groundSpeed * dtSec) % 100000;
    for (var i = 0; i < clouds.length; i++) {
      var c = clouds[i];
      c.x -= (c.v + groundSpeed * 0.025) * dtSec;
      if (c.x < -90) { c.x = GW + 50 + Math.random() * 60; c.y = 45 + Math.random() * 190; }
    }
    for (var k = puffs.length - 1; k >= 0; k--) {
      var f = puffs[k];
      f.age += dtSec;
      if (f.age >= f.life) { puffs.splice(k, 1); continue; }
      f.x += f.vx * dtSec; f.y += f.vy * dtSec; f.vx *= 0.97;
    }
  }

  // ------------------------------------------------------------------ 状态与结算
  function clearActiveFx() {
    cloudWave = null; vibPulses = []; landing = null; burst = null; puffs = [];
  }
  function resetToIdle(now) {
    clearActiveFx();
    state = 'idle'; N = 0; pipes = []; aS = 0; nextSuctionStepAt = 0;
    result = null; flightTime = 0;
    bird.x = BIRD_X; bird.y = STUMP_TOP_Y - BIRD_R - 1; bird.vy = 0; bird.rotation = 0;
    out = { s: 0, v: 0, e: 0 }; lastSent = { s: 0, v: 0, e: 0 }; lastSentReal = now;
    readyHint = '';
    updateCfgSummary(); updateUi(now); draw(now);
  }

  function flapNow(now) {
    if (state !== 'flying') return;
    bird.vy = FLAP_V;
    wingPhase = 0;
    addFlapPulse(now);
    spawnFlapPuffs();
    out.v = vibAt(now);
    out.e = 0;
    sendOutput(now, true);
    updateUi(now); draw(now);
  }

  function beginFlightFromIdle(now) {
    if (state !== 'idle') return false;
    if (bridge) {
      if (!nativeReady) { readyHint = '尚未就绪，请先连接啵啵贝并停止声控采集'; updateUi(now); return false; }
      var res = '扑翅启动失败';
      try { res = String(bridge.flapStart()); } catch (err) { res = '扑翅启动失败：' + err; }
      if (res !== 'OK') { readyHint = res || '暂时无法起飞'; updateUi(now); return false; }
      readConfigFromBridge();
    }
    clearActiveFx();
    result = null; N = 0; pipes = []; flightTime = 0;
    bird.x = BIRD_X; bird.y = STUMP_TOP_Y - BIRD_R - 1; bird.vy = FLAP_V; bird.rotation = -0.15;
    aS = heightRatioAt(bird.y);
    state = 'flying';
    pipes.push(makePipe(FIRST_PIPE_X));
    addFlapPulse(now);
    spawnFlapPuffs();
    nextSuctionStepAt = now;
    sampleSuction(now);
    out.v = vibAt(now); out.e = 0;
    sendOutput(now, true);
    updateUi(now); draw(now);
    return true;
  }

  function startGlide(now) {
    if (state !== 'flying' || cfg.mode !== 'standard') return false;
    state = 'gliding';
    cloudWave = null; vibPulses = [];
    out.v = 0; out.e = 0;
    if (bird.vy < 30) bird.vy = 30; // 收翅即开始下降
    aS = heightRatioAt(bird.y);
    sampleSuction(now);
    sendOutput(now, true);
    updateUi(now); draw(now);
    return true;
  }

  function beginLanding(now) {
    var spec = landingSpecFor(N);
    state = 'landing';
    cloudWave = null; vibPulses = [];
    aS = 0; out.v = 0; out.e = 0;
    bird.y = GROUND_Y - BIRD_R + 2; bird.vy = 0; bird.rotation = 0.35;
    landing = { startReal: now, durMs: spec.durMs, peakPct: spec.peakPct, totalMs: spec.durMs + AFTERGLOW_MS, N_at: N };
    sampleSuction(now);
    sendOutput(now, true);
    updateUi(now); draw(now);
  }

  function finishZeroAndStop(now) {
    zeroAndStopNative(now);
  }

  function finishLanding(now) {
    if (!landing) return;
    result = { type: 'seal', mode: 'standard', N: landing.N_at, waveSec: landing.durMs / 1000 };
    landing = null;
    state = 'result';
    finishZeroAndStop(now);
    updateUi(now); draw(now);
  }

  function triggerBurst(now) {
    var hard = cfg.mode === 'hardcore';
    var T = hard ? cfg.burstSeconds : standardBurstForN(N);
    var could = (!hard && N >= 1) ? landingSpecFor(N).durMs / 1000 : null;
    cloudWave = null; vibPulses = []; landing = null; puffs = [];
    burst = {
      startReal: now, rampMs: BURST_RAMP_MS, Tms: T * 1000, tSec: T,
      startS: out.s, startV: out.v, pS: cfg.pSuction, pV: cfg.pVibration,
      cElectric: cfg.cElectric, electricEnabled: cfg.electricEnabled
    };
    result = { type: 'burst', mode: cfg.mode, N: N, burstSec: T, couldSealSec: could };
    state = 'bursting';
    out = burstSnapshot(now);
    sendOutput(now, true);
    updateUi(now); draw(now);
  }

  function triggerColdFailure(now) {
    clearActiveFx();
    result = { type: 'cold', mode: 'standard', N: 0 };
    state = 'result';
    finishZeroAndStop(now);
    updateUi(now); draw(now);
  }

  function crash(now) {
    if (state !== 'flying') return;
    if (cfg.mode === 'standard' && N === 0) { triggerColdFailure(now); return; }
    triggerBurst(now);
  }

  function endBurst(now) {
    if (!burst) return;
    burst = null;
    state = 'result';
    finishZeroAndStop(now);
    updateUi(now); draw(now);
  }

  function handlePass(now) {
    N++;
    var fifth = (N % 5 === 0);
    addPassSequence(now, fifth ? 3 : 2);
    if (fifth) {
      cloudWave = {
        startReal: now, durMs: CLOUD_WAVE_MS,
        peakRaw: Math.min(cfg.dSuction, aS * cfg.dSuction + 0.2 * cfg.dSuction)
      };
      sampleSuction(now);
    }
  }

  function emergency(now) {
    if (!isActive()) return;
    clearActiveFx();
    result = { type: 'abort', reason: '紧急停止（X / 红色按钮）' };
    state = 'result';
    finishZeroAndStop(now);
    updateUi(now); draw(now);
  }
  function forceStop(reason) {
    var now = nowMs();
    if (isActive()) {
      clearActiveFx();
      result = { type: 'abort', reason: reason || '原生已强制停止' };
      state = 'result';
      finishZeroAndStop(now);
      updateUi(now); draw(now);
    } else {
      resetToIdle(now);
    }
  }

  // ------------------------------------------------------------------ 主循环更新
  function updateFrame(dtMs) {
    var now = nowMs();
    var dt = clamp(dtMs / 1000, 0, 0.05);
    updateAmbient(dt);
    pruneVib(now);

    if (state === 'idle') {
      wingPhase += dt * 4;
      bird.rotation = 0;
      out = { s: 0, v: 0, e: 0 };
      updateUi(now); draw(now);
      return;
    }

    if (state === 'flying') {
      flightTime += dt;
      wingPhase += dt * 16;
      bird.vy = Math.min(bird.vy + GRAVITY * dt, MAX_FALL);
      bird.y += bird.vy * dt;
      if (bird.y < CEILING_Y) { bird.y = CEILING_Y; if (bird.vy < 0) bird.vy = 0; }
      updateRotation(dt, false);

      for (var i = 0; i < pipes.length; i++) pipes[i].x -= PIPE_SPEED * dt;
      ensurePipeAhead();

      var crashed = false;
      for (var j = 0; j < pipes.length; j++) {
        var p = pipes[j];
        if (!p.passed && bird.x - HIT_R >= p.x + PIPE_W) {
          p.passed = true;
          handlePass(now);
        }
      }
      var kept = [];
      for (var k = 0; k < pipes.length; k++) if (pipes[k].x + PIPE_W > -8) kept.push(pipes[k]);
      pipes = kept;

      if (bird.y + HIT_R >= GROUND_Y) { bird.y = GROUND_Y; crashed = true; }
      if (!crashed) {
        for (var m = 0; m < pipes.length; m++) if (hitsPipe(pipes[m])) { crashed = true; break; }
      }
      if (crashed) {
        crash(now);
      } else {
        aS += (heightRatioAt(bird.y) - aS) * (1 - Math.exp(-dt / TAU_S));
        if (cloudWave && now - cloudWave.startReal >= cloudWave.durMs) cloudWave = null;
        if (now >= nextSuctionStepAt) sampleSuction(now);
        out.v = vibAt(now);
        out.e = 0;
      }
    } else if (state === 'gliding') {
      flightTime += dt;
      wingPhase += dt * 3;
      bird.vy = Math.min(bird.vy + GLIDE_GRAVITY * dt, GLIDE_MAX_FALL);
      bird.y += bird.vy * dt;
      updateRotation(dt, true);
      for (var g = 0; g < pipes.length; g++) pipes[g].x -= PIPE_SPEED * dt;
      var keptGlide = [];
      for (var h = 0; h < pipes.length; h++) if (pipes[h].x + PIPE_W > -8) keptGlide.push(pipes[h]);
      pipes = keptGlide;
      aS += (heightRatioAt(bird.y) - aS) * (1 - Math.exp(-dt / TAU_S));
      if (bird.y + HIT_R >= GROUND_Y) {
        bird.y = GROUND_Y;
        aS = 0;
        beginLanding(now);
      } else {
        out.v = 0; out.e = 0;
        if (now >= nextSuctionStepAt) sampleSuction(now);
      }
    } else if (state === 'landing') {
      if (landing && now - landing.startReal >= landing.totalMs) {
        finishLanding(now);
      } else {
        out.v = 0; out.e = 0;
        if (now >= nextSuctionStepAt) sampleSuction(now);
      }
    } else if (state === 'bursting') {
      if (burst) {
        if (now - burst.startReal >= burst.rampMs + burst.Tms) {
          endBurst(now);
        } else {
          out = burstSnapshot(now);
        }
      }
    }

    if (isActive()) sendOutput(now, false);
    else if (state === 'result' || state === 'idle') out = { s: 0, v: 0, e: 0 };

    updateUi(now); draw(now);
  }

  function frame() {
    var now = nowMs();
    var dt = Math.min(50, Math.max(0, now - lastFrameReal));
    lastFrameReal = now;
    updateFrame(dt);
    if (!manualMode) requestAnimationFrame(frame);
  }

  // ------------------------------------------------------------------ UI 状态
  function stateLabel() {
    if (state === 'idle') return '待机';
    if (state === 'flying') return '飞行中';
    if (state === 'gliding') return '收翅滑翔';
    if (state === 'landing') return '落地结算';
    if (state === 'bursting') return '爆表中';
    if (state === 'result') return '已结束';
    return state;
  }
  function resultTitle(r) {
    if (r.type === 'seal') return '收翅成功';
    if (r.type === 'cold') return '试飞失败';
    if (r.type === 'burst') return r.mode === 'hardcore' ? '硬核版 · 爆表归零' : '爆表 · 已归零';
    return '已中止';
  }
  function resultText(r) {
    if (r.type === 'seal') {
      return '标准版 · 飞过 ' + r.N + ' 根 · 收翅成功 · 落地浪 ' + secText(r.waveSec) + ' 秒';
    }
    if (r.type === 'cold') {
      return '标准版 · 试飞失败 · 未通过管子 · 未触发爆表';
    }
    if (r.type === 'burst') {
      if (r.mode === 'standard') {
        return '标准版 · 飞过 ' + r.N + ' 根 · 本可收翅：' + secText(r.couldSealSec) +
          ' 秒 → 实际兑现：0；爆表：' + r.burstSec + ' 秒 · 已归零，可立即再来一局';
      }
      return '硬核版 · 飞过 ' + r.N + ' 根 · 爆表：' + r.burstSec + ' 秒 · 已归零，可立即再来一局';
    }
    return '已中止 · ' + (r.reason || '中止') + '\n三通道已立即归零，不计成绩、不进入奖励或惩罚。';
  }

  function updateUi(now) {
    var aPct = (state === 'idle' || state === 'landing' || state === 'result') ? 0 : Math.round(heightRatioAt(bird.y) * 100);
    nEl.textContent = String(N);
    heightEl.textContent = aPct + '%';
    outEl.textContent = out.s + ' / ' + out.v + ' / ' + out.e;
    modeStatEl.textContent = (cfg.mode === 'hardcore' ? '硬核' : '标准') + ' · ' + stateLabel();
    updateCfgSummary();

    var showOverlay = state === 'result' && !!result;
    overlayEl.classList.toggle('hidden', !showOverlay);
    if (showOverlay) {
      var t = resultTitle(result), s = resultText(result);
      if (ovTitleEl.textContent !== t) ovTitleEl.textContent = t;
      if (ovSubEl.textContent !== s) ovSubEl.textContent = s;
    }

    var label = '扑翅（空格 / ↑）', flapEnabled = true, glideEnabled = false;
    if (state === 'idle') {
      label = '扑翅 / 起飞（空格 / ↑）';
    } else if (state === 'flying') {
      label = '扑翅（空格 / ↑）';
      glideEnabled = cfg.mode === 'standard';
    } else if (state === 'gliding') {
      label = '收翅滑翔中…'; flapEnabled = false;
    } else if (state === 'landing') {
      label = '落地结算中…'; flapEnabled = false;
    } else if (state === 'bursting') {
      label = '爆表中…'; flapEnabled = false;
    } else if (state === 'result') {
      label = '再来一局（空格）'; flapEnabled = true;
    }
    if (btnFlap.textContent !== label) btnFlap.textContent = label;
    btnFlap.disabled = !flapEnabled;
    btnGlide.style.display = cfg.mode === 'hardcore' ? 'none' : '';
    btnGlide.disabled = !glideEnabled;
    btnEmergency.disabled = !isActive();

    var stat = '';
    if (state === 'idle') {
      stat = readyHint || (nativeReady
        ? '待机 · 点击 / 空格 / ↑ 扑翅起飞 · 可在上方调整下一局设置'
        : '等待蓝牙连接就绪…');
    } else if (state === 'flying') {
      stat = '飞行中 · 已通过 ' + N + ' 根 · ' + (cfg.mode === 'standard' ? '↓ / 收翅可安全落地' : '硬核版：撞毁必爆表');
    } else if (state === 'gliding') {
      stat = '收翅滑翔中 · 成绩已锁定 ' + N + ' 根 · 不再判定碰撞，等待触地';
    } else if (state === 'landing' && landing) {
      var le = now - landing.startReal;
      if (le < landing.durMs) {
        stat = '落地浪 ' + secText(landing.durMs / 1000) + ' 秒 · 峰值 ' + landing.peakPct + '%×D吸 · 剩余 ' + ceilSec(landing.durMs - le) + ' 秒';
      } else {
        stat = '余韵 · 约 15%×D吸 呼吸渐隐 4 秒 · 剩余 ' + ceilSec(landing.totalMs - le) + ' 秒';
      }
    } else if (state === 'bursting' && burst) {
      var be = now - burst.startReal;
      var left = Math.max(0, burst.rampMs + burst.Tms - be);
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

  function drawCloud(x, y, s) {
    ctx.save();
    ctx.translate(x, y); ctx.scale(s, s);
    ctx.fillStyle = 'rgba(255,255,255,0.86)';
    ctx.beginPath();
    ctx.arc(0, 0, 21, 0, Math.PI * 2);
    ctx.arc(22, -6, 16, 0, Math.PI * 2);
    ctx.arc(-21, 3, 15, 0, Math.PI * 2);
    ctx.arc(11, 7, 15, 0, Math.PI * 2);
    ctx.arc(-8, -9, 14, 0, Math.PI * 2);
    ctx.arc(34, 4, 11, 0, Math.PI * 2);
    ctx.fill();
    ctx.restore();
  }

  function drawBackground() {
    var sky = ctx.createLinearGradient(0, 0, 0, GROUND_Y);
    sky.addColorStop(0, '#3f9fbd');
    sky.addColorStop(0.48, '#61c9cf');
    sky.addColorStop(1, '#b8ebc5');
    ctx.fillStyle = sky; ctx.fillRect(0, 0, GW, GH);

    var sun = ctx.createRadialGradient(322, 92, 4, 322, 92, 110);
    sun.addColorStop(0, 'rgba(255,247,190,0.95)');
    sun.addColorStop(0.25, 'rgba(255,233,150,0.55)');
    sun.addColorStop(1, 'rgba(255,233,150,0)');
    ctx.fillStyle = sun; ctx.beginPath(); ctx.arc(322, 92, 110, 0, Math.PI * 2); ctx.fill();

    for (var i = 0; i < clouds.length; i++) drawCloud(clouds[i].x, clouds[i].y, clouds[i].s);

    // 远山（简化地景，沿用上游蓝天+城市的清新配色）
    ctx.fillStyle = 'rgba(113,190,158,0.38)';
    ctx.beginPath(); ctx.moveTo(0, GROUND_Y);
    ctx.quadraticCurveTo(70, 350, 160, GROUND_Y); ctx.quadraticCurveTo(250, 330, 360, GROUND_Y);
    ctx.lineTo(400, GROUND_Y); ctx.closePath(); ctx.fill();
    ctx.fillStyle = 'rgba(86,160,135,0.34)';
    ctx.beginPath(); ctx.moveTo(120, GROUND_Y);
    ctx.quadraticCurveTo(240, 386, 330, GROUND_Y); ctx.quadraticCurveTo(370, 368, 410, GROUND_Y);
    ctx.closePath(); ctx.fill();
  }

  function drawGround() {
    ctx.fillStyle = '#68bd39'; ctx.fillRect(0, GROUND_Y, GW, 7);
    ctx.fillStyle = '#ded895'; ctx.fillRect(0, GROUND_Y + 7, GW, GROUND_H - 7);
    ctx.fillStyle = '#c8b864';
    var sw = 28, off = groundScroll % (sw * 2);
    for (var x = -off; x < GW + sw; x += sw * 2) {
      ctx.fillRect(x, GROUND_Y + 24, sw, 5);
      ctx.fillRect(x + sw, GROUND_Y + 56, sw, 5);
    }
    ctx.fillStyle = '#3d6f25'; ctx.fillRect(0, GROUND_Y, GW, 2);
    ctx.fillStyle = 'rgba(255,255,255,0.18)'; ctx.fillRect(0, GROUND_Y + 2, GW, 3);
  }

  function drawPipe(px, topH) {
    var capH = 28, capOv = 4;
    var bodyX = px, capX = px - capOv, capW = PIPE_W + capOv * 2;
    var botY = topH + PIPE_GAP, botH = GROUND_Y - botY;
    function body(x, y, w, h) {
      if (h <= 0) return;
      var g = ctx.createLinearGradient(x, 0, x + w, 0);
      g.addColorStop(0, '#4c8a1d'); g.addColorStop(0.15, '#8fd644');
      g.addColorStop(0.43, '#a0e855'); g.addColorStop(0.62, '#73bf2e');
      g.addColorStop(0.88, '#568f1e'); g.addColorStop(1, '#376710');
      ctx.fillStyle = g; ctx.fillRect(x, y, w, h);
      ctx.fillStyle = 'rgba(255,255,255,0.20)'; ctx.fillRect(x + w * 0.18, y, 3, h);
      ctx.fillStyle = 'rgba(0,0,0,0.12)'; ctx.fillRect(x + w * 0.74, y, 4, h);
      ctx.strokeStyle = '#2a5a10'; ctx.lineWidth = 1.5; ctx.strokeRect(x + 0.75, y + 0.75, w - 1.5, h - 1.5);
    }
    function cap(x, y, w, h) {
      var g = ctx.createLinearGradient(x, 0, x + w, 0);
      g.addColorStop(0, '#4c8a1d'); g.addColorStop(0.15, '#8fd644');
      g.addColorStop(0.42, '#a0e855'); g.addColorStop(0.64, '#73bf2e');
      g.addColorStop(0.9, '#568f1e'); g.addColorStop(1, '#376710');
      ctx.fillStyle = g; roundRect(ctx, x, y, w, h, 4); ctx.fill();
      ctx.fillStyle = 'rgba(255,255,255,0.24)'; ctx.fillRect(x + 5, y + 3, 3, h - 6);
      ctx.strokeStyle = '#2a5a10'; ctx.lineWidth = 1.7; roundRect(ctx, x, y, w, h, 4); ctx.stroke();
    }
    body(bodyX, 0, PIPE_W, Math.max(0, topH - capH));
    cap(capX, topH - capH, capW, capH);
    cap(capX, botY, capW, capH);
    body(bodyX, botY + capH, PIPE_W, Math.max(0, botH - capH));
  }

  function drawStump() {
    var x = STUMP_X - STUMP_W / 2, top = STUMP_TOP_Y + 5;
    var g = ctx.createLinearGradient(x, 0, x + STUMP_W, 0);
    g.addColorStop(0, '#6e4427'); g.addColorStop(0.28, '#b4743b');
    g.addColorStop(0.55, '#d29151'); g.addColorStop(0.82, '#925b31'); g.addColorStop(1, '#5d371f');
    ctx.fillStyle = g;
    roundRect(ctx, x, top, STUMP_W, GROUND_Y - top + 6, 7); ctx.fill();
    ctx.strokeStyle = '#4a2a15'; ctx.lineWidth = 2; ctx.stroke();
    // 木纹
    ctx.strokeStyle = 'rgba(74,42,21,0.45)'; ctx.lineWidth = 1.5;
    for (var i = 0; i < 3; i++) {
      ctx.beginPath(); ctx.moveTo(x + 12 + i * 11, top + 24 + i * 12);
      ctx.quadraticCurveTo(x + 17 + i * 11, top + 58, x + 13 + i * 11, GROUND_Y - 8); ctx.stroke();
    }
    // 顶部年轮
    ctx.fillStyle = '#e2aa68'; ctx.beginPath(); ctx.ellipse(STUMP_X, top + 5, STUMP_W / 2 + 3, 9, 0, 0, Math.PI * 2); ctx.fill();
    ctx.strokeStyle = '#6f4628'; ctx.lineWidth = 2; ctx.stroke();
    ctx.strokeStyle = 'rgba(111,70,40,0.55)'; ctx.lineWidth = 1.2;
    ctx.beginPath(); ctx.ellipse(STUMP_X, top + 5, STUMP_W / 2 - 9, 4.8, 0, 0, Math.PI * 2); ctx.stroke();
    // 小叶子
    ctx.fillStyle = '#74c93c'; ctx.beginPath(); ctx.ellipse(x + STUMP_W + 2, top + 4, 9, 4, -0.55, 0, Math.PI * 2); ctx.fill();
    ctx.fillStyle = '#a8eb6d'; ctx.beginPath(); ctx.ellipse(x - 4, top + 10, 8, 3.5, 0.65, 0, Math.PI * 2); ctx.fill();
  }

  function drawBird(x, y, rot, flying) {
    ctx.save();
    ctx.translate(x, y);
    ctx.rotate(rot || 0);
    // 尾羽
    ctx.fillStyle = '#ffc04d';
    ctx.strokeStyle = '#9a5a11'; ctx.lineWidth = 1.6;
    ctx.beginPath(); ctx.moveTo(-10, -3); ctx.lineTo(-24, -9); ctx.lineTo(-20, -1);
    ctx.lineTo(-26, 5); ctx.lineTo(-10, 6); ctx.closePath(); ctx.fill(); ctx.stroke();
    // 身体
    var g = ctx.createRadialGradient(-5, -6, 2, 0, 0, 21);
    g.addColorStop(0, '#fff7b8'); g.addColorStop(0.28, '#ffe04a');
    g.addColorStop(0.62, '#ffc72f'); g.addColorStop(0.88, '#f29b14'); g.addColorStop(1, '#dd8008');
    ctx.fillStyle = g;
    ctx.beginPath(); ctx.ellipse(-1, 0, 16.5, 14, -0.06, 0, Math.PI * 2); ctx.fill();
    ctx.strokeStyle = '#8b520a'; ctx.lineWidth = 2; ctx.stroke();
    // 肚皮
    ctx.fillStyle = '#fff2c0'; ctx.beginPath(); ctx.ellipse(3, 5.5, 9, 5.8, 0.08, 0, Math.PI * 2); ctx.fill();
    // 翅膀
    var flap = flying ? Math.sin(wingPhase) : Math.sin(wingPhase) * 0.5;
    ctx.save();
    ctx.translate(-3.5, 1.5); ctx.rotate(-0.2 + flap * 0.42);
    ctx.fillStyle = '#fffaf0'; ctx.strokeStyle = '#c99a4b'; ctx.lineWidth = 1.4;
    ctx.beginPath(); ctx.ellipse(0, 0, 10, 5.8, 0, 0, Math.PI * 2); ctx.fill(); ctx.stroke();
    ctx.fillStyle = '#ffffff'; ctx.beginPath(); ctx.ellipse(1, -1, 5.5, 3.1, 0, 0, Math.PI * 2); ctx.fill();
    ctx.restore();
    // 眼睛
    ctx.fillStyle = '#ffffff'; ctx.beginPath(); ctx.arc(6.5, -5.5, 5.3, 0, Math.PI * 2); ctx.fill();
    ctx.strokeStyle = '#3c2a17'; ctx.lineWidth = 1.5; ctx.stroke();
    ctx.fillStyle = '#1b1410'; ctx.beginPath(); ctx.arc(8.2, -5.4, 2.7, 0, Math.PI * 2); ctx.fill();
    ctx.fillStyle = '#ffffff'; ctx.beginPath(); ctx.arc(9.1, -6.5, 0.95, 0, Math.PI * 2); ctx.fill();
    // 喙
    ctx.fillStyle = '#f3432d'; ctx.strokeStyle = '#8d1e12'; ctx.lineWidth = 1.2;
    ctx.beginPath(); ctx.moveTo(13, -2.5); ctx.lineTo(27.5, 0.8); ctx.lineTo(13, 3); ctx.closePath(); ctx.fill(); ctx.stroke();
    ctx.fillStyle = '#d52d1b';
    ctx.beginPath(); ctx.moveTo(13, 3); ctx.lineTo(24, 3.2); ctx.lineTo(13, 8); ctx.closePath(); ctx.fill(); ctx.stroke();
    ctx.restore();
  }

  function drawPuffs() {
    for (var i = 0; i < puffs.length; i++) {
      var p = puffs[i], t = clamp(p.age / p.life, 0, 1);
      ctx.save(); ctx.globalAlpha = (1 - t) * 0.42;
      ctx.fillStyle = '#ffffff'; ctx.beginPath(); ctx.arc(p.x, p.y, p.r * (1 + t * 1.2), 0, Math.PI * 2); ctx.fill();
      ctx.restore();
    }
  }

  function drawTopScore() {
    ctx.save(); ctx.textAlign = 'center'; ctx.textBaseline = 'middle';
    ctx.fillStyle = 'rgba(8,38,45,0.34)';
    roundRect(ctx, GW / 2 - 58, 20, 116, 104, 24); ctx.fill();
    ctx.strokeStyle = 'rgba(255,255,255,0.16)'; ctx.lineWidth = 1.5;
    roundRect(ctx, GW / 2 - 58, 20, 116, 104, 24); ctx.stroke();
    ctx.font = '900 56px "Arial Black", -apple-system, "Microsoft YaHei", sans-serif';
    ctx.lineJoin = 'round'; ctx.lineWidth = 8; ctx.strokeStyle = 'rgba(34,70,72,0.62)';
    ctx.strokeText(String(N), GW / 2, 67);
    ctx.fillStyle = '#ffffff'; ctx.fillText(String(N), GW / 2, 67);
    ctx.font = '700 13px -apple-system, "Microsoft YaHei", sans-serif';
    ctx.lineWidth = 4; ctx.strokeStyle = 'rgba(34,70,72,0.5)';
    ctx.strokeText('已通过管数', GW / 2, 105);
    ctx.fillStyle = 'rgba(255,255,255,0.92)'; ctx.fillText('已通过管数', GW / 2, 105);
    ctx.restore();
  }

  function drawIdlePrompt() {
    ctx.save(); ctx.textAlign = 'center';
    ctx.lineJoin = 'round';
    // 柔和的深色底板：保证云层经过时标题与提示仍然清晰
    ctx.fillStyle = 'rgba(9,44,53,0.40)';
    roundRect(ctx, GW / 2 - 150, 62, 300, 210, 24); ctx.fill();
    ctx.strokeStyle = 'rgba(255,255,255,0.18)'; ctx.lineWidth = 1.5;
    roundRect(ctx, GW / 2 - 150, 62, 300, 210, 24); ctx.stroke();
    ctx.font = '900 60px "Arial Black", -apple-system, "Microsoft YaHei", sans-serif';
    ctx.lineWidth = 10; ctx.strokeStyle = 'rgba(22,76,82,0.62)';
    ctx.strokeText('扑翅', GW / 2, 128);
    ctx.fillStyle = '#fff8d6'; ctx.fillText('扑翅', GW / 2, 128);
    ctx.font = '700 18px -apple-system, "Microsoft YaHei", sans-serif';
    ctx.lineWidth = 5; ctx.strokeStyle = 'rgba(22,76,82,0.55)';
    ctx.strokeText('点一下，向上扑翅', GW / 2, 170);
    ctx.fillStyle = '#ffffff'; ctx.fillText('点一下，向上扑翅', GW / 2, 170);
    ctx.font = '600 12.5px -apple-system, "Microsoft YaHei", sans-serif';
    ctx.lineWidth = 4;
    ctx.strokeText('飞得越高，吮吸越强 · 松手就会下落', GW / 2, 196);
    ctx.fillStyle = 'rgba(255,255,255,0.92)'; ctx.fillText('飞得越高，吮吸越强 · 松手就会下落', GW / 2, 196);
    // 待机呼吸提示
    var pulse = 0.5 + 0.5 * Math.sin(ambientTime * 3.2);
    ctx.globalAlpha = 0.72 + 0.28 * pulse;
    ctx.font = '700 13px -apple-system, "Microsoft YaHei", sans-serif';
    ctx.fillStyle = '#fff9d9'; ctx.fillText('点击画面 / 按空格 / ↑ 起飞', GW / 2, 242);
    ctx.restore();
  }

  function drawStateChip(text, color, y) {
    ctx.save(); ctx.font = '700 14px -apple-system, "Microsoft YaHei", sans-serif';
    var w = ctx.measureText(text).width + 30;
    ctx.fillStyle = 'rgba(10,35,40,0.68)'; roundRect(ctx, GW / 2 - w / 2, y - 16, w, 32, 16); ctx.fill();
    ctx.strokeStyle = color; ctx.lineWidth = 1.5; roundRect(ctx, GW / 2 - w / 2, y - 16, w, 32, 16); ctx.stroke();
    ctx.fillStyle = '#ffffff'; ctx.textAlign = 'center'; ctx.textBaseline = 'middle';
    ctx.fillText(text, GW / 2, y + 0.5);
    ctx.restore();
  }

  function draw(now) {
    if (!ctx) return;
    drawBackground();

    if (state !== 'idle') {
      for (var i = 0; i < pipes.length; i++) drawPipe(pipes[i].x, pipes[i].topH);
    }
    drawGround();
    if (state === 'idle') {
      drawStump();
      var bob = Math.sin(ambientTime * 2.2) * 2.4;
      drawBird(BIRD_X, STUMP_TOP_Y - BIRD_R - 1 + bob, 0, false);
      drawIdlePrompt();
    } else {
      drawPuffs();
      drawBird(bird.x, bird.y, bird.rotation, state === 'flying');
      if (state !== 'result') drawTopScore();
      if (state === 'gliding') {
        drawStateChip('收翅滑翔 · 已锁定 ' + N + ' 根', '#ffd166', 142);
      } else if (state === 'landing' && landing) {
        var e = now - landing.startReal;
        drawStateChip(e < landing.durMs ? '落地浪 · 峰值 ' + landing.peakPct + '%' : '余韵 · 渐隐 4 秒', '#8ef0c4', 142);
      } else if (state === 'bursting' && burst) {
        var elapsed = now - burst.startReal;
        var left = Math.max(0, burst.rampMs + burst.Tms - elapsed);
        // 爆表时红色边缘警示
        var vg = ctx.createRadialGradient(GW / 2, GH * 0.42, 120, GW / 2, GH * 0.42, 370);
        vg.addColorStop(0, 'rgba(255,60,80,0)');
        vg.addColorStop(0.72, 'rgba(255,60,80,0.10)');
        vg.addColorStop(1, 'rgba(255,45,70,0.36)');
        ctx.fillStyle = vg; ctx.fillRect(0, 0, GW, GH);
        drawStateChip('爆表 · 剩余 ' + secText(left / 1000) + ' 秒', '#ff6b8b', 142);
      }
    }
  }

  function fitCanvas() {
    if (!stageEl || !shellEl) return;
    var sw = stageEl.clientWidth, sh = stageEl.clientHeight;
    if (sw <= 0 || sh <= 0) return;
    var w = Math.min(sw, sh * GW / GH);
    shellEl.style.width = Math.max(120, Math.floor(w)) + 'px';
    shellEl.style.height = Math.max(180, Math.floor(w * GH / GW)) + 'px';
  }

  // ------------------------------------------------------------------ 输入
  function handlePrimaryButton(now) {
    if (state === 'result') { resetToIdle(now); return; }
    if (state === 'idle') { beginFlightFromIdle(now); return; }
    if (state === 'flying') { flapNow(now); }
  }
  function handleCanvasPointer(now) {
    if (state === 'idle') { beginFlightFromIdle(now); return; }
    if (state === 'flying') { flapNow(now); }
  }
  function glideAction(now) {
    if (cfg.mode === 'standard' && state === 'flying') { startGlide(now); }
  }

  function handleKey(e) {
    var k = e.key;
    var code = e.code || '';
    var isSpace = code === 'Space' || k === ' ' || k === 'Spacebar' || k === 'Space';
    var isUp = code === 'ArrowUp' || k === 'ArrowUp';
    var isDown = code === 'ArrowDown' || k === 'ArrowDown';
    var isX = k === 'x' || k === 'X';
    if (!isSpace && !isUp && !isDown && !isX) return; // P / Esc 等不绑定：本游戏没有暂停
    e.preventDefault();
    if (e.repeat && (isSpace || isUp || isDown)) return;
    var now = nowMs();
    if (isX) { emergency(now); return; }
    if (isDown) { glideAction(now); return; }
    if (isSpace) {
      if (state === 'result') { resetToIdle(now); return; }
      if (state === 'idle') { beginFlightFromIdle(now); return; }
      if (state === 'flying') { flapNow(now); return; }
      return;
    }
    if (isUp) {
      if (state === 'idle') { beginFlightFromIdle(now); return; }
      if (state === 'flying') { flapNow(now); }
    }
  }

  canvas.addEventListener('pointerdown', function (e) {
    if (e.button !== undefined && e.button !== 0) return;
    e.preventDefault();
    handleCanvasPointer(nowMs());
  });
  canvas.addEventListener('contextmenu', function (e) { e.preventDefault(); });
  btnFlap.addEventListener('click', function () { handlePrimaryButton(nowMs()); });
  btnGlide.addEventListener('click', function () { glideAction(nowMs()); });
  btnEmergency.addEventListener('click', function () { emergency(nowMs()); });
  document.addEventListener('keydown', handleKey);
  document.addEventListener('visibilitychange', function () {
    if (document.hidden && isActive()) forceStop('页面隐藏');
  });
  window.addEventListener('blur', function () {
    if (!manualMode && isActive()) forceStop('失去焦点');
  });
  window.addEventListener('resize', fitCanvas);

  // ------------------------------------------------------------------ 原生桥 / 测试接口
  function snapshot(now) {
    var pipesOut = [];
    for (var i = 0; i < pipes.length; i++) {
      pipesOut.push({ x: Math.round(pipes[i].x * 100) / 100, topH: Math.round(pipes[i].topH * 100) / 100, gap: PIPE_GAP, passed: pipes[i].passed });
    }
    var vibOut = [];
    for (var v = 0; v < vibPulses.length; v++) {
      if (vibPulses[v].end > now - 30) vibOut.push({ start: vibPulses[v].start, end: vibPulses[v].end, level: vibPulses[v].level });
    }
    return {
      state: state, N: N, mode: cfg.mode, burstSeconds: cfg.burstSeconds,
      a: heightRatioAt(bird.y), aS: aS,
      bird: { x: bird.x, y: bird.y, vy: bird.vy, rotation: bird.rotation },
      pipes: pipesOut,
      out: { s: out.s, v: out.v, e: out.e },
      lastSent: { s: lastSent.s, v: lastSent.v, e: lastSent.e },
      cloudWave: (cloudWave && now - cloudWave.startReal < cloudWave.durMs) ? {
        active: true, startReal: cloudWave.startReal, durMs: cloudWave.durMs,
        peakRaw: cloudWave.peakRaw, remainingMs: cloudWave.durMs - (now - cloudWave.startReal)
      } : null,
      vibPulses: vibOut,
      landing: landing ? {
        durMs: landing.durMs, peakPct: landing.peakPct, totalMs: landing.totalMs,
        N: landing.N_at, elapsedMs: now - landing.startReal, remainingMs: landing.totalMs - (now - landing.startReal)
      } : null,
      burst: burst ? {
        elapsedMs: now - burst.startReal, rampMs: burst.rampMs, Tms: burst.Tms, tSec: burst.tSec,
        pS: burst.pS, pV: burst.pV, cElectric: burst.cElectric, electricEnabled: burst.electricEnabled,
        remainingHighMs: Math.max(0, burst.rampMs + burst.Tms - (now - burst.startReal))
      } : null,
      result: result, cfg: cfgPublic(),
      nativeReady: nativeReady, readyHint: readyHint,
      frame: { wingPhase: wingPhase, flightTime: flightTime, ambientTime: ambientTime }
    };
  }

  window.BoboFlap = {
    setReady: function (ready, message) {
      nativeReady = !!ready;
      if (typeof message === 'string' && message.length) readyHint = message;
      updateUi(nowMs());
    },
    setConfig: function (json) {
      try { cfg = normalizeCfg(typeof json === 'string' ? JSON.parse(json) : json); } catch (e) { /* ignore */ }
      updateCfgSummary(); updateUi(nowMs()); draw(nowMs());
    },
    forceStop: function (reason) { forceStop(reason || '原生已强制停止'); },
    getState: function () { return snapshot(nowMs()); }
  };

  if (manualMode) {
    window.BoboFlap.__test = {
      advance: function (ms) {
        var rem = ms;
        while (rem > 0) {
          var d = Math.min(10, rem);
          testClock += d; rem -= d;
          updateFrame(d);
        }
      },
      snapshot: function () { return snapshot(nowMs()); },
      setConfig: function (c) { cfg = normalizeCfg(c); updateCfgSummary(); updateUi(nowMs()); draw(nowMs()); },
      setReady: function (r, msg) { nativeReady = !!r; if (msg) readyHint = msg; updateUi(nowMs()); },
      pressKey: function (keyName, repeat) { handleKey({ key: keyName, code: keyName, repeat: !!repeat, preventDefault: function () {} }); },
      tapCanvas: function () { handleCanvasPointer(nowMs()); },
      primary: function () { handlePrimaryButton(nowMs()); },
      restart: function () { resetToIdle(nowMs()); },
      glide: function () { glideAction(nowMs()); },
      emergency: function () { emergency(nowMs()); },
      forceStop: function (reason) { forceStop(reason); },
      crash: function () { crash(nowMs()); },
      setBird: function (x, y, vy, rotation) {
        if (x !== undefined && x !== null) bird.x = x;
        if (y !== undefined && y !== null) bird.y = y;
        if (vy !== undefined && vy !== null) bird.vy = vy;
        if (rotation !== undefined && rotation !== null) bird.rotation = rotation;
        if (state === 'flying' || state === 'gliding') aS = heightRatioAt(bird.y);
        updateUi(nowMs()); draw(nowMs());
      },
      setN: function (n) { N = Math.max(0, Math.floor(n || 0)); updateUi(nowMs()); draw(nowMs()); },
      clearPipes: function () { pipes = []; },
      addPipe: function (x, topH, passed) {
        pipes.push({ x: x, topH: topH === undefined ? 200 : topH, passed: !!passed });
        pipes.sort(function (a, b) { return a.x - b.x; });
      },
      reset: function () { resetToIdle(nowMs()); }
    };
  }

  // ------------------------------------------------------------------ 初始化
  initAmbient();
  fitCanvas();
  updateCfgSummary();
  updateUi(nowMs());
  draw(nowMs());
  if (!manualMode) { lastFrameReal = nowMs(); requestAnimationFrame(frame); }
})();
