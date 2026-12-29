/*
 * 贪吃蛇：体温（规则书 v3 · 啵啵贝 Pro 适配版）
 * 纯前端游戏逻辑 + 原生 BLE 桥：每个 tick 计算三路目标值，调用 AndroidGame.snakeOutput(s,v,e)。
 * 原生负责 BLE 写入并在离开页面/失焦/断链/退后台时立即归零并中止本局。
 *
 * 规则书未给出的波形细节（实现约定，便于可重复验证）：
 *  - 呼吸底噪：标称值 ±3 个百分点（相对 D 吸）× sin(2πt/4s)，钳制在 [0, D吸]；薄凉恒 0。
 *  - 周期慢浪/潮汐/金果浪：半正弦包络，时长与峰值按规则书；升档浪 0.4s 上涌到 60% 后 0.4s 落到新档底噪。
 *  - 灼热上浮：1.5s 内 0.15s 升起 → 保持 → 0.15s 落回，峰 80%×D吸。
 *  - 临界冲顶：0.2s 升到 100% → 保持 2.0s → 0.3s 落回底噪；每次果都重新冲顶（若未被打断）。
 *  - 蜕皮浪：缓升 20% → 峰值平台 55% → 缓落 25%（落到 15%×D吸），随后 4s 余韵呼吸渐隐。
 *  - 金果浪：1.5s 半正弦，底噪从旧档过渡到新档，峰值 100%×D吸。
 *  - 冰莓：0.4s 从当前吮吸值平滑下扫到 0，再用 1.0s 淡入新档底噪呼吸。
 *  - 爆表：0.25s 落雷（吮吸/震动从当前值升到 P），随后 T 秒满档高压，震动 2Hz（0.25s on / 0.25s off）；
 *          微电流仅当“启用电流加罚”且 C电>0 时与震动 on 窗口同步 0.25s；T 到立即三路归零。
 *          T = 玩家自选的“惩罚模式时间”（cfg.penaltySeconds，1–120 秒，默认 10 秒），不再按档位查表或加刑。
 *  - v1.0.5：已删除暂停/恢复机制，以及爆表后的强制冷却 60s；局末归零后可直接重新开始。
 *  - v1.0.6：任何一局结束后都无冷却、无等待确认；按钮统一为「开始游戏」，点击即重置整局（冷启动）并开始。
 */
(function () {
  'use strict';

  var bridge = window.AndroidGame || null;
  var COLS = 20, ROWS = 20;
  var AFTERGLOW_MS = 4000;

  var TIERS = [
    { key: 'cool', name: '薄凉', speed: 4.0, basePct: 0, slow: null, moltSec: 1.0, moltPeakPct: 50 },
    { key: 'warm', name: '微温', speed: 4.5, basePct: 20, slow: null, moltSec: 2.0, moltPeakPct: 70 },
    { key: 'hot', name: '发热', speed: 5.0, basePct: 40, slow: { intervalMs: 5000, peakPct: 60, durMs: 1500 }, moltSec: 3.0, moltPeakPct: 85 },
    { key: 'scorch', name: '灼热', speed: 5.5, basePct: 60, slow: { intervalMs: 4000, peakPct: 75, durMs: 1500 }, moltSec: 4.5, moltPeakPct: 100 },
    { key: 'crit', name: '临界', speed: 6.0, basePct: 80, slow: { intervalMs: 3000, peakPct: 100, durMs: 2000 }, moltSec: 6.0, moltPeakPct: 100 }
  ];
  var TIER_COLORS = ['#7fd8ff', '#4fe3a5', '#ffd166', '#ffb45e', '#ff6b8b'];
  var DEFAULT_CFG = { dSuction: 20, pSuction: 45, dVibration: 30, pVibration: 70, cElectric: 0, electricEnabled: false, penaltySeconds: 10 };
  var cfg = normalizeCfg(DEFAULT_CFG);

  var $ = function (id) { return document.getElementById(id); };
  var canvas = $('board');
  var ctx = canvas.getContext('2d');
  var tierBadge = $('tierBadge');
  var tierNameEl = $('tierName');
  var tierSpeedEl = $('tierSpeed');
  var lenValEl = $('lenVal');
  var timeValEl = $('timeVal');
  var fruitValEl = $('fruitVal');
  var outValEl = $('outVal');
  var overlayEl = $('overlay');
  var ovTitleEl = $('ovTitle');
  var ovSubEl = $('ovSub');
  var ovCountdownEl = $('ovCountdown');
  var statusTextEl = $('statusText');
  var cfgSummaryEl = $('cfgSummary');
  var btnStart = $('btnStart');
  var btnMolt = $('btnMolt');
  var btnEmergency = $('btnEmergency');

  var manualMode = !!window.__snakeManual;
  var testClock = 0;
  var testFreezeMovement = false;
  var lastUiAt = -1;

  var state = 'idle'; // idle | playing | molting | bursting | result | aborted
  var snake = [{ x: 10, y: 10 }, { x: 9, y: 10 }, { x: 8, y: 10 }];
  var dir = { x: 1, y: 0 };
  var dirQueue = [];
  var moveAccumulator = 0;
  var gameClock = 0;
  var tierIdx = 0;
  var counts = { red: 0, gold: 0, ice: 0 };
  var red = null, gold = null, ice = null;
  var periodicNextAt = null;
  var iceNextAt = null;
  var transient = null;
  var vibrationPulse = null;
  var molt = null;
  var burst = null;
  var result = null;
  var out = { s: 0, v: 0, e: 0 };
  var lastSent = { s: 0, v: 0, e: 0 };
  var lastSentReal = -1e12;
  var nativeReady = !bridge;
  var readyHint = '';
  var lastFrameReal = 0;

  function nowMs() {
    return manualMode ? testClock : performance.now();
  }

  function clamp(x, lo, hi) {
    if (!isFinite(x)) return lo;
    return Math.min(hi, Math.max(lo, x));
  }

  function smooth(x) {
    x = clamp(x, 0, 1);
    return x * x * (3 - 2 * x);
  }

  function normalizeCfg(raw) {
    raw = raw || {};
    var ds = clamp(parseFloat(raw.dSuction), 1, 100); if (!isFinite(ds)) ds = DEFAULT_CFG.dSuction;
    var ps = clamp(parseFloat(raw.pSuction), ds, 100); if (!isFinite(ps)) ps = Math.max(ds, DEFAULT_CFG.pSuction);
    var dv = clamp(parseFloat(raw.dVibration), 1, 100); if (!isFinite(dv)) dv = DEFAULT_CFG.dVibration;
    var pv = clamp(parseFloat(raw.pVibration), dv, 100); if (!isFinite(pv)) pv = Math.max(dv, DEFAULT_CFG.pVibration);
    var ce = clamp(parseFloat(raw.cElectric), 0, 100); if (!isFinite(ce)) ce = 0;
    var psec = clamp(parseFloat(raw.penaltySeconds), 1, 120); if (!isFinite(psec)) psec = 10;
    return {
      dSuction: Math.round(ds), pSuction: Math.round(ps),
      dVibration: Math.round(dv), pVibration: Math.round(pv),
      cElectric: Math.round(ce), electricEnabled: !!raw.electricEnabled,
      penaltySeconds: Math.round(psec)
    };
  }

  function readConfigFromBridge() {
    if (bridge && typeof bridge.getSnakeConfig === 'function') {
      try {
        cfg = normalizeCfg(JSON.parse(String(bridge.getSnakeConfig())));
      } catch (e) { /* use previous */ }
    }
    updateCfgSummary();
  }

  function updateCfgSummary() {
    if (cfgSummaryEl) {
      cfgSummaryEl.textContent = 'D吸 ' + cfg.dSuction + ' · P吸 ' + cfg.pSuction +
        ' · D震 ' + cfg.dVibration + ' · P震 ' + cfg.pVibration +
        ' · C电 ' + (cfg.electricEnabled ? cfg.cElectric : '关') + ' · 罚 ' + cfg.penaltySeconds + 's';
    }
  }

  function tierForLength(len) {
    if (len >= 15) return 4;
    if (len >= 12) return 3;
    if (len >= 9) return 2;
    if (len >= 6) return 1;
    return 0;
  }

  function ceilSec(ms) { return Math.max(0, Math.ceil(ms / 1000)); }

  function baselineAt(ti, now) {
    var t = TIERS[ti];
    if (t.basePct <= 0) return 0;
    var amp = 3; // 相对 D 的百分点
    return cfg.dSuction * (t.basePct + amp * Math.sin(2 * Math.PI * now / 4000)) / 100;
  }

  function setPulse(pulses, now) {
    var total = 0;
    for (var i = 0; i < pulses.length; i++) total = Math.max(total, pulses[i].offset + pulses[i].dur);
    vibrationPulse = { startReal: now, pulses: pulses, total: total };
  }

  function vibrationAt(now) {
    if (!vibrationPulse) return 0;
    var e = now - vibrationPulse.startReal;
    if (e >= vibrationPulse.total) { vibrationPulse = null; return 0; }
    for (var i = 0; i < vibrationPulse.pulses.length; i++) {
      var p = vibrationPulse.pulses[i];
      if (e >= p.offset && e < p.offset + p.dur) return p.levelPct * cfg.dVibration / 100;
    }
    return 0;
  }

  function setTransient(t) {
    if (!t) return;
    if (!transient || t.force || t.priority >= transient.priority) transient = t;
  }

  function critSurge(now) {
    return { kind: 'crit', startReal: now, durMs: 2500, priority: 2, peakPct: 100, basePct: 80 };
  }

  function scorchSurge(now) {
    return { kind: 'scorch', startReal: now, durMs: 1500, priority: 2, peakPct: 80, basePct: 60 };
  }

  function transientSuction(t, now) {
    var D = cfg.dSuction;
    var e = now - t.startReal;
    var p = clamp(e / t.durMs, 0, 1);
    if (t.kind === 'rise') {
      var peak = t.peakPct * D / 100, oldB = t.oldBasePct * D / 100, newB = t.newBasePct * D / 100;
      if (p < 0.5) return oldB + (peak - oldB) * smooth(p / 0.5);
      return peak + (newB - peak) * smooth((p - 0.5) / 0.5);
    }
    if (t.kind === 'gold') {
      var base = (t.oldBasePct + (t.newBasePct - t.oldBasePct) * p) * D / 100;
      var peakG = t.peakPct * D / 100;
      return base + (peakG - base) * Math.sin(Math.PI * p);
    }
    if (t.kind === 'crit') {
      var peakC = t.peakPct * D / 100, baseC = t.basePct * D / 100;
      if (e < 200) return baseC + (peakC - baseC) * smooth(e / 200);
      if (e < 2200) return peakC;
      if (e < 2500) return peakC + (baseC - peakC) * smooth((e - 2200) / 300);
      return baseC;
    }
    if (t.kind === 'scorch') {
      var peakS = t.peakPct * D / 100, baseS = t.basePct * D / 100;
      if (e < 150) return baseS + (peakS - baseS) * smooth(e / 150);
      if (e < 1350) return peakS;
      if (e < 1500) return peakS + (baseS - peakS) * smooth((e - 1350) / 150);
      return baseS;
    }
    if (t.kind === 'slow') {
      var baseSlow = t.basePct * D / 100, peakSlow = t.peakPct * D / 100;
      return baseSlow + (peakSlow - baseSlow) * Math.sin(Math.PI * p);
    }
    if (t.kind === 'ice') {
      if (e < 400) return t.startS * (1 - smooth(e / 400));
      if (e < 1400) return baselineAt(t.toTierIdx, now) * smooth((e - 400) / 1000);
      return baselineAt(t.toTierIdx, now);
    }
    return baselineAt(tierIdx, now);
  }

  function moltSuction(now) {
    var waveMs = molt.durMs;
    var e = now - molt.startReal;
    if (e < waveMs) {
      var p = clamp(e / waveMs, 0, 1);
      var peak = molt.peakPct * cfg.dSuction / 100;
      var end = 0.15 * cfg.dSuction;
      if (p < 0.2) return molt.startS + (peak - molt.startS) * smooth(p / 0.2);
      if (p < 0.75) return peak;
      return peak + (end - peak) * smooth((p - 0.75) / 0.25);
    }
    var aft = e - waveMs;
    if (aft >= AFTERGLOW_MS) return 0;
    var pp = aft / AFTERGLOW_MS;
    return 0.15 * cfg.dSuction * (1 - pp) * (0.9 + 0.1 * Math.sin(2 * Math.PI * aft / AFTERGLOW_MS));
  }

  function computeOutputs(now) {
    if (state === 'playing') {
      var s = transient ? transientSuction(transient, now) : baselineAt(tierIdx, now);
      s = clamp(Math.round(s), 0, cfg.dSuction);
      var v = clamp(Math.round(vibrationAt(now)), 0, cfg.dVibration);
      return { s: s, v: v, e: 0 };
    }
    if (state === 'molting') {
      return { s: clamp(Math.round(moltSuction(now)), 0, cfg.dSuction), v: 0, e: 0 };
    }
    if (state === 'bursting') {
      var e = now - burst.startReal;
      var pS = cfg.pSuction, pV = cfg.pVibration;
      if (e < burst.rampMs) {
        var bk = clamp(e / burst.rampMs, 0, 1);
        return {
          s: clamp(Math.round(burst.startS + (pS - burst.startS) * bk), 0, pS),
          v: clamp(Math.round(burst.startV + (pV - burst.startV) * bk), 0, pV),
          e: 0
        };
      }
      var hp = e - burst.rampMs;
      if (hp < burst.Tms) {
        var on = (hp % 500) < 250;
        var ec = (burst.electricEnabled && burst.cElectric > 0 && on) ? Math.round(burst.cElectric) : 0;
        return { s: pS, v: on ? pV : 0, e: clamp(ec, 0, burst.cElectric) };
      }
      return { s: 0, v: 0, e: 0 };
    }
    return { s: 0, v: 0, e: 0 };
  }

  function sendOutput(now, force) {
    var o = computeOutputs(now);
    out = o;
    var changed = o.s !== lastSent.s || o.v !== lastSent.v || o.e !== lastSent.e;
    var shouldSend = force || (changed && now - lastSentReal >= 30);
    if (shouldSend) {
      if (bridge && typeof bridge.snakeOutput === 'function') {
        try { bridge.snakeOutput(o.s, o.v, o.e); } catch (e) { /* 原生不可用时忽略，页面仍显示状态 */ }
      }
      lastSent = { s: o.s, v: o.v, e: o.e };
      lastSentReal = now;
    }
  }

  function forceZeroAndStop(now) {
    out = { s: 0, v: 0, e: 0 };
    lastSent = { s: 0, v: 0, e: 0 };
    if (bridge) {
      try { bridge.snakeOutput(0, 0, 0); } catch (e) { /* ignore */ }
      try { if (typeof bridge.snakeStop === 'function') bridge.snakeStop(); } catch (e) { /* ignore */ }
    }
    lastSentReal = now;
  }

  function isRoundActive() {
    return state === 'playing' || state === 'molting' || state === 'bursting';
  }

  function usedCells() {
    var occ = {};
    function mark(x, y) { occ[x + ',' + y] = true; }
    for (var i = 0; i < snake.length; i++) mark(snake[i].x, snake[i].y);
    if (red) mark(red.x, red.y);
    if (gold) mark(gold.x, gold.y);
    if (ice) mark(ice.x, ice.y);
    return occ;
  }

  function randomEmptyCell() {
    var occ = usedCells();
    var free = [];
    for (var y = 0; y < ROWS; y++) {
      for (var x = 0; x < COLS; x++) {
        if (!occ[x + ',' + y]) free.push({ x: x, y: y });
      }
    }
    if (!free.length) return null;
    return free[Math.floor(Math.random() * free.length)];
  }

  function random15000to20000() {
    return 15000 + Math.random() * 5000;
  }

  function toMs(sec) { return Math.round(sec * 1000); }
  function secText(sec) { return sec.toFixed(1); }

  function setState(newState) { state = newState; }

  function startRound(now) {
    snake = [{ x: 10, y: 10 }, { x: 9, y: 10 }, { x: 8, y: 10 }];
    dir = { x: 1, y: 0 };
    dirQueue = [];
    moveAccumulator = 0;
    gameClock = 0;
    tierIdx = 0;
    counts = { red: 0, gold: 0, ice: 0 };
    red = gold = ice = null;
    periodicNextAt = null;
    iceNextAt = null;
    transient = null;
    vibrationPulse = null;
    molt = null;
    burst = null;
    result = null;
    out = { s: 0, v: 0, e: 0 };
    lastSent = { s: 0, v: 0, e: 0 };
    lastSentReal = now;
    setState('playing');
    var cell = randomEmptyCell();
    if (!cell) { autoMolt(now); return; }
    red = { x: cell.x, y: cell.y };
    sendOutput(now, true);
    updateUi(now);
  }

  function autoMolt(now) {
    if (state === 'playing') startMolt(now);
  }

  function handleTierChange(oldIdx, newIdx, now) {
    tierIdx = newIdx;
    if (oldIdx !== newIdx) {
      var slow = TIERS[newIdx].slow;
      periodicNextAt = slow ? gameClock + slow.intervalMs : null;
      if (newIdx < 2) {
        ice = null;
        iceNextAt = null;
      } else if (oldIdx < 2) {
        ice = null;
        iceNextAt = gameClock + 8000;
      }
    }
  }

  function spawnRed(now) {
    var cell = randomEmptyCell();
    if (!cell) { autoMolt(now); return; }
    red = { x: cell.x, y: cell.y };
  }

  function trySpawnGold(now) {
    if (gold) return; // 每种最多 1 颗
    var cell = randomEmptyCell();
    if (!cell) { autoMolt(now); return; }
    gold = { x: cell.x, y: cell.y, expiresAt: gameClock + 6000 };
  }

  function eatRed(now) {
    var oldIdx = tierIdx;
    red = null;
    counts.red++;
    // 已 unshift 新头；不 pop 尾 => 长度 +1
    var newIdx = tierForLength(snake.length);
    handleTierChange(oldIdx, newIdx, now);
    if (newIdx === 4) {
      setTransient(critSurge(now));
    } else if (newIdx === 3) {
      setTransient(scorchSurge(now));
    } else if (newIdx > oldIdx) {
      setTransient({
        kind: 'rise', startReal: now, durMs: 800, priority: 1, peakPct: 60,
        oldBasePct: TIERS[oldIdx].basePct, newBasePct: TIERS[newIdx].basePct
      });
    }
    setPulse([{ offset: 0, dur: 200, levelPct: 40 }], now);
    if (counts.red > 0 && counts.red % 5 === 0) {
      trySpawnGold(now);
      if (state !== 'playing') return;
    }
    spawnRed(now);
  }

  function eatGold(now) {
    var oldIdx = tierIdx;
    gold = null;
    counts.gold++;
    // 已 unshift 新头；不 pop 尾再复制一节尾 => 长度 +2
    var tail = snake[snake.length - 1];
    snake.push({ x: tail.x, y: tail.y });
    var newIdx = tierForLength(snake.length);
    handleTierChange(oldIdx, newIdx, now);
    setTransient({
      kind: 'gold', startReal: now, durMs: 1500, priority: 3, peakPct: 100,
      oldBasePct: TIERS[oldIdx].basePct, newBasePct: TIERS[newIdx].basePct
    });
    setPulse([
      { offset: 0, dur: 200, levelPct: 50 },
      { offset: 400, dur: 200, levelPct: 50 },
      { offset: 800, dur: 200, levelPct: 50 }
    ], now);
  }

  function eatIce(now) {
    var oldIdx = tierIdx;
    ice = null;
    counts.ice++;
    // 已 unshift 新头；再 pop 4 次（正常尾 + 3 节）=> 长度 -3
    for (var i = 0; i < 4 && snake.length > 1; i++) snake.pop();
    var newIdx = tierForLength(snake.length);
    handleTierChange(oldIdx, newIdx, now);
    if (newIdx >= 2) iceNextAt = gameClock + random15000to20000();
    else { ice = null; iceNextAt = null; }
    setTransient({
      kind: 'ice', startReal: now, durMs: 1400, priority: 4, force: true,
      startS: out.s, toTierIdx: newIdx
    });
    vibrationPulse = null; // 取消当前震动脉冲并归零
  }

  function stepSnake(now) {
    if (dirQueue.length) dir = dirQueue.shift();
    var head = snake[0];
    var nx = head.x + dir.x, ny = head.y + dir.y;
    if (nx < 0 || nx >= COLS || ny < 0 || ny >= ROWS) { crash(now); return; }
    for (var i = 0; i < snake.length; i++) {
      if (snake[i].x === nx && snake[i].y === ny) { crash(now); return; }
    }
    snake.unshift({ x: nx, y: ny });
    if (red && nx === red.x && ny === red.y) { eatRed(now); return; }
    if (gold && nx === gold.x && ny === gold.y) { eatGold(now); return; }
    if (ice && nx === ice.x && ny === ice.y) { eatIce(now); return; }
    snake.pop();
  }

  function updateFruits(now) {
    if (gold && gameClock >= gold.expiresAt) gold = null; // 过期不补
    if (tierIdx >= 2) {
      if (!ice && iceNextAt !== null && gameClock >= iceNextAt) {
        var c = randomEmptyCell();
        if (!c) { autoMolt(now); return; }
        ice = { x: c.x, y: c.y, expiresAt: gameClock + 6000 };
        iceNextAt = null;
      }
      if (ice && gameClock >= ice.expiresAt) {
        ice = null;
        if (tierIdx >= 2) iceNextAt = gameClock + random15000to20000();
      }
    } else if (ice) {
      ice = null; iceNextAt = null;
    }
  }

  function startMolt(now) {
    if (state !== 'playing') return;
    var t = TIERS[tierIdx];
    transient = null;
    vibrationPulse = null;
    dirQueue = [];
    molt = {
      tierIdx: tierIdx, durMs: toMs(t.moltSec), peakPct: t.moltPeakPct,
      startReal: now, startS: out.s, totalMs: toMs(t.moltSec) + AFTERGLOW_MS
    };
    setState('molting');
    sendOutput(now, true);
    updateUi(now);
  }

  function finishMolt(now) {
    if (!molt || state !== 'molting') return;
    result = {
      type: 'molt', tierIdx: molt.tierIdx, waveSec: molt.durMs / 1000,
      len: snake.length, red: counts.red, gold: counts.gold, ice: counts.ice,
      durationMs: gameClock
    };
    molt = null;
    setState('result');
    forceZeroAndStop(now);
    updateUi(now);
  }

  function crash(now) {
    if (state !== 'playing') return;
    var oldIdx = tierIdx;
    var t = TIERS[oldIdx];
    periodicNextAt = null;
    iceNextAt = null;
    gold = null;
    ice = null;
    transient = null;
    vibrationPulse = null;
    dirQueue = [];
    if (oldIdx === 0) {
      result = { type: 'cold', tierIdx: 0, durationMs: gameClock, len: snake.length, red: counts.red, gold: counts.gold, ice: counts.ice };
      setState('result');
      forceZeroAndStop(now);
      updateUi(now);
      return;
    }
    var T = cfg.penaltySeconds;
    burst = {
      startReal: now, rampMs: 250, Tms: T * 1000, startS: out.s, startV: out.v,
      pS: cfg.pSuction, pV: cfg.pVibration, cElectric: cfg.cElectric,
      electricEnabled: !!cfg.electricEnabled, crashTierIdx: oldIdx, tSec: T, couldSec: t.moltSec
    };
    result = {
      type: 'burst', tierIdx: oldIdx, couldSec: t.moltSec, burstSec: T,
      len: snake.length, red: counts.red, gold: counts.gold, ice: counts.ice, durationMs: gameClock
    };
    setState('bursting');
    sendOutput(now, true);
    updateUi(now);
  }

  function endBurst(now) {
    if (!burst || state !== 'bursting') return;
    burst = null;
    setState('result');
    forceZeroAndStop(now);
    updateUi(now);
  }

  function abortRound(reason, now) {
    if (!isRoundActive()) return;
    now = nowMs();
    setState('aborted');
    result = { type: 'abort', reason: reason || '用户中止' };
    molt = null; burst = null; transient = null; vibrationPulse = null;
    periodicNextAt = null; iceNextAt = null; dirQueue = [];
    // 用原生通道立即归零，再停止会话
    out = { s: 0, v: 0, e: 0 };
    lastSent = { s: 0, v: 0, e: 0 };
    if (bridge) {
      try { bridge.snakeOutput(0, 0, 0); } catch (e) { /* ignore */ }
      try { if (typeof bridge.snakeStop === 'function') bridge.snakeStop(); } catch (e) { /* ignore */ }
    }
    lastSentReal = now;
    updateUi(now);
  }

  function emergencyAction() {
    var now = nowMs();
    if (isRoundActive()) abortRound('紧急停止（X / 红色按钮）', now);
  }

  // ------------------------------------------------------------------ 输入
  function queueDirection(dx, dy) {
    if (state !== 'playing') return;
    var last = dirQueue.length ? dirQueue[dirQueue.length - 1] : dir;
    if (dx === -last.x && dy === -last.y) return; // 禁止 180° 反向
    if (dx === last.x && dy === last.y) return;
    if (dirQueue.length < 2) dirQueue.push({ x: dx, y: dy });
  }

  var DIR_MAP = {
    up: [0, -1], down: [0, 1], left: [-1, 0], right: [1, 0]
  };

  function handleKey(e) {
    var key = e.key;
    if (key === 'ArrowUp' || key === 'w' || key === 'W') { queueDirection(0, -1); e.preventDefault(); }
    else if (key === 'ArrowDown' || key === 's' || key === 'S') { queueDirection(0, 1); e.preventDefault(); }
    else if (key === 'ArrowLeft' || key === 'a' || key === 'A') { queueDirection(-1, 0); e.preventDefault(); }
    else if (key === 'ArrowRight' || key === 'd' || key === 'D') { queueDirection(1, 0); e.preventDefault(); }
    else if (key === ' ' || key === 'Spacebar' || key === 'Space') { e.preventDefault(); startMolt(nowMs()); }
    else if (key === 'p' || key === 'P' || key === 'Escape') { e.preventDefault(); /* v1.0.5: 暂停机制已删除，忽略 */ }
    else if (key === 'x' || key === 'X') { e.preventDefault(); emergencyAction(); }
  }

  document.addEventListener('keydown', handleKey);
  Array.prototype.forEach.call(document.querySelectorAll('.dpad-btn'), function (btn) {
    btn.addEventListener('click', function () {
      var d = DIR_MAP[btn.getAttribute('data-dir')];
      if (d) queueDirection(d[0], d[1]);
    });
  });

  var touchStart = null;
  canvas.addEventListener('touchstart', function (e) {
    if (e.touches && e.touches.length) {
      touchStart = { x: e.touches[0].clientX, y: e.touches[0].clientY };
    }
  }, { passive: true });
  canvas.addEventListener('touchmove', function (e) { e.preventDefault(); }, { passive: false });
  canvas.addEventListener('touchend', function (e) {
    if (!touchStart || !e.changedTouches || !e.changedTouches.length) { touchStart = null; return; }
    var dx = e.changedTouches[0].clientX - touchStart.x;
    var dy = e.changedTouches[0].clientY - touchStart.y;
    touchStart = null;
    if (Math.max(Math.abs(dx), Math.abs(dy)) < 20) return;
    if (Math.abs(dx) > Math.abs(dy)) queueDirection(dx > 0 ? 1 : -1, 0);
    else queueDirection(0, dy > 0 ? 1 : -1);
  }, { passive: true });

  // ------------------------------------------------------------------ 主循环
  function updateUi(now) {
    var t = TIERS[tierIdx];
    tierNameEl.textContent = t.name;
    tierNameEl.style.color = TIER_COLORS[tierIdx];
    tierBadge.style.borderColor = TIER_COLORS[tierIdx] + '66';
    tierBadge.style.background = TIER_COLORS[tierIdx] + '18';
    tierSpeedEl.textContent = t.speed.toFixed(1) + ' 格/秒';
    lenValEl.textContent = String(snake.length || 0);
    var totalSec = Math.floor(gameClock / 1000);
    var mm = Math.floor(totalSec / 60), ss = totalSec % 60;
    timeValEl.textContent = (mm < 10 ? '0' : '') + mm + ':' + (ss < 10 ? '0' : '') + ss;
    fruitValEl.textContent = counts.red + ' / ' + counts.gold + ' / ' + counts.ice;
    outValEl.textContent = out.s + ' / ' + out.v + ' / ' + out.e;

    var hint = readyHint;
    var showOverlay = true;
    var title = '', sub = '', count = '';
    var startLabel = '开始游戏';
    var startEnabled = false;
    var moltEnabled = false;
    var emergencyEnabled = isRoundActive();

    if (state === 'idle') {
      title = '准备好了吗？';
      sub = '蛇身即体温：吃红果升温，在临界时撞毁最烫。\n规则书 v3 基础玩法 · 20×20 · 五档体温 · 蜕皮兑现奖励浪 / 撞毁爆表（惩罚时间可自选，默认 10 秒）。\n本版本无暂停、无冷却。';
      if (!bridge) sub += '\n本地预览模式（无蓝牙输出）';
      else if (!nativeReady) sub += '\n' + (hint || '等待蓝牙连接就绪…');
      startEnabled = nativeReady;
      if (bridge && !nativeReady) startLabel = '等待就绪…';
    } else if (state === 'playing') {
      showOverlay = false;
      startLabel = '进行中…';
      moltEnabled = true;
    } else if (state === 'molting') {
      var elapsed = now - molt.startReal;
      var td = TIERS[molt.tierIdx];
      if (elapsed < molt.durMs) {
        title = '蜕皮结算';
        sub = '兑现档位：' + td.name + ' · 蜕皮浪 ' + secText(molt.durMs / 1000) + ' 秒 · 峰值 ' + molt.peakPct + '%×D吸\n缓升 → 峰值平台 → 缓落';
        count = ceilSec(molt.durMs - elapsed) + ' 秒';
      } else {
        title = '蜕皮余韵';
        sub = '波后余韵：吮吸在约 15%×D吸 的呼吸起伏上 4 秒内渐隐到零；震动 / 微电流为 0。';
        count = ceilSec(molt.totalMs - elapsed) + ' 秒';
      }
    } else if (state === 'bursting') {
      var be = now - burst.startReal;
      var bt = TIERS[burst.crashTierIdx];
      title = '爆表！';
      if (be < burst.rampMs) {
        sub = '撞毁档位：' + bt.name + '\n落雷：0.25 秒内吮吸/震动升至惩罚上限…';
        count = '落雷';
      } else {
        var highLeft = burst.Tms - (be - burst.rampMs);
        sub = '撞毁档位：' + bt.name + ' · 爆表 ' + burst.tSec + ' 秒\n吮吸 P吸 恒定；震动 2Hz 重击节拍（0.25s 满档 / 0.25s 0）；微电流' + (burst.electricEnabled && burst.cElectric > 0 ? '同步窗口 ' + burst.cElectric : '关闭') + '。';
        count = '剩余 ' + ceilSec(highLeft) + ' 秒';
      }
    } else if (state === 'result') {
      if (result && result.type === 'molt') {
        title = '蜕皮结算';
        sub = TIERS[result.tierIdx].name + ' · 兑现 ' + secText(result.waveSec) + ' 秒\n档位：' + TIERS[result.tierIdx].name + ' · 蛇长：' + result.len +
          '\n红果 ' + result.red + ' · 金果 ' + result.gold + ' · 冰莓 ' + result.ice +
          '\n本局时长：' + formatDuration(result.durationMs) + ' · 兑现浪时长：' + secText(result.waveSec) + ' 秒\n奖励结束，无冷却；点击「开始游戏」即可重置并开始新一局。';
        startLabel = '开始游戏';
      } else if (result && result.type === 'burst') {
        title = '爆表结束';
        sub = TIERS[result.tierIdx].name + ' · 本可兑现 ' + secText(result.couldSec) + ' 秒 → 实际兑现：0\n爆表：' + result.burstSec + ' 秒（已结束，三通道归零）\n无冷却；点击「开始游戏」即可重置并开始新一局。';
        startLabel = '开始游戏';
      } else if (result && result.type === 'cold') {
        title = '中止（冷启动）';
        sub = '薄凉档撞毁：普通停止，无惩罚、不计成绩。\n本局时长：' + formatDuration(result.durationMs) + '。';
        startLabel = '开始游戏';
      }
      startEnabled = nativeReady;
      if (bridge && !nativeReady) { startLabel = '等待就绪…'; }
    } else if (state === 'aborted') {
      title = '已中止';
      sub = '原因：' + (result && result.reason ? result.reason : '中止') + '\n三通道已立即归零；本局作废、不计成绩、不进入奖励或惩罚。';
      startLabel = '开始游戏';
      startEnabled = nativeReady;
      if (bridge && !nativeReady) startLabel = '等待就绪…';
    }

    if (state === 'idle' || state === 'result' || state === 'aborted' || state === 'molting' || state === 'bursting') {
      showOverlay = true;
    }
    overlayEl.classList.toggle('hidden', !showOverlay);
    if (showOverlay) {
      if (ovTitleEl.textContent !== title) ovTitleEl.textContent = title;
      if (ovSubEl.textContent !== sub) ovSubEl.textContent = sub;
      if (ovCountdownEl.textContent !== count) ovCountdownEl.textContent = count;
    }
    if (btnStart.textContent !== startLabel) btnStart.textContent = startLabel;
    btnStart.disabled = !startEnabled;
    btnMolt.disabled = !moltEnabled;
    btnEmergency.disabled = !emergencyEnabled;
    // 状态行
    var stat = '';
    if (state === 'playing') stat = '档位由蛇长实时决定：' + TIERS[tierIdx].name + ' · ' + TIERS[tierIdx].speed.toFixed(1) + ' 格/秒 · 吃红果升温，空格蜕皮';
    else if (state === 'molting') stat = '蜕皮结算进行中（紧急停止仍有效）';
    else if (state === 'bursting') stat = '爆表进行中 · 结束即归零 · 无冷却';
    else if (state === 'result' && result && result.type === 'burst') stat = TIERS[result.tierIdx].name + ' · 本可兑现 ' + secText(result.couldSec) + ' 秒 · 爆表 ' + result.burstSec + ' 秒';
    else if (state === 'result' && result && result.type === 'molt') stat = TIERS[result.tierIdx].name + ' · 兑现 ' + secText(result.waveSec) + ' 秒';
    else if (state === 'aborted') stat = '已中止 · 不计成绩';
    else stat = hint || (nativeReady ? '连接就绪 · 等待开始' : '等待蓝牙连接就绪…');
    if (statusTextEl.textContent !== stat) statusTextEl.textContent = stat;

    // 配置摘要（每局会从原生刷新）
    // 画布与 HUD 数值已在上面更新
  }

  function formatDuration(ms) {
    var sec = Math.floor(ms / 1000);
    var m = Math.floor(sec / 60), s = sec % 60;
    return (m < 10 ? '0' : '') + m + ':' + (s < 10 ? '0' : '') + s;
  }

  function updateFrame(dt) {
    var now = nowMs();
    if (state === 'playing') {
      gameClock += dt;
      if (periodicNextAt !== null && gameClock >= periodicNextAt) {
        var slow = TIERS[tierIdx].slow;
        if (slow) {
          periodicNextAt = gameClock + slow.intervalMs;
          if (!transient) {
            setTransient({
              kind: 'slow', startReal: now, durMs: slow.durMs, priority: 0,
              peakPct: slow.peakPct, basePct: TIERS[tierIdx].basePct
            });
          }
        } else {
          periodicNextAt = null;
        }
      }
      if (state === 'playing') updateFruits(now);
      if (state === 'playing' && !testFreezeMovement) {
        moveAccumulator += dt;
        var guard = 0;
        while (state === 'playing' && guard < 24) {
          var interval = 1000 / TIERS[tierIdx].speed;
          if (moveAccumulator < interval) break;
          moveAccumulator -= interval;
          guard++;
          stepSnake(now);
          if (state !== 'playing') break;
          // 走路期间果实时序推进很小；不重复触发周期慢浪
        }
      }
      if (state === 'playing' && transient && now - transient.startReal >= transient.durMs) {
        transient = null;
      }
    } else if (state === 'molting') {
      if (now - molt.startReal >= molt.totalMs) finishMolt(now);
    } else if (state === 'bursting') {
      if (now - burst.startReal >= burst.rampMs + burst.Tms) endBurst(now);
    }

    if (state === 'playing' || state === 'molting' || state === 'bursting') {
      sendOutput(now, false);
    } else {
      out = { s: 0, v: 0, e: 0 };
    }
    updateUi(now);
    draw(now);
  }

  function frame(ts) {
    var now = nowMs();
    var dt = Math.min(250, Math.max(0, now - lastFrameReal));
    lastFrameReal = now;
    updateFrame(dt);
    if (!manualMode) requestAnimationFrame(frame);
  }

  // ------------------------------------------------------------------ 绘制
  function draw(now) {
    if (!ctx) return;
    var W = canvas.width, H = canvas.height;
    var cell = W / COLS;
    ctx.clearRect(0, 0, W, H);
    // 背景
    ctx.fillStyle = '#0e0a17';
    ctx.fillRect(0, 0, W, H);
    // 棋盘格（微弱明暗）
    for (var y = 0; y < ROWS; y++) {
      for (var x = 0; x < COLS; x++) {
        ctx.fillStyle = ((x + y) % 2 === 0) ? 'rgba(255,255,255,0.018)' : 'rgba(255,255,255,0.006)';
        ctx.fillRect(x * cell, y * cell, cell, cell);
      }
    }
    ctx.strokeStyle = 'rgba(255,255,255,0.045)';
    ctx.lineWidth = 1;
    for (var i = 0; i <= COLS; i++) {
      ctx.beginPath(); ctx.moveTo(i * cell + 0.5, 0); ctx.lineTo(i * cell + 0.5, H); ctx.stroke();
      ctx.beginPath(); ctx.moveTo(0, i * cell + 0.5); ctx.lineTo(W, i * cell + 0.5); ctx.stroke();
    }
    // 果实：红果、金果、冰莓
    function drawFruit(f, color, glyph) {
      if (!f) return;
      var cx = (f.x + 0.5) * cell, cy = (f.y + 0.5) * cell;
      var r = cell * 0.32;
      ctx.save();
      ctx.shadowColor = color; ctx.shadowBlur = 14;
      ctx.fillStyle = color;
      ctx.beginPath(); ctx.arc(cx, cy, r, 0, Math.PI * 2); ctx.fill();
      ctx.restore();
      ctx.fillStyle = '#160f20';
      ctx.font = 'bold ' + Math.round(cell * 0.46) + 'px sans-serif';
      ctx.textAlign = 'center'; ctx.textBaseline = 'middle';
      ctx.fillText(glyph, cx, cy + 1);
    }
    drawFruit(red, '#ff5c7a', '●');
    drawFruit(gold, '#ffd166', '★');
    drawFruit(ice, '#7fd8ff', '◆');
    // 蛇身（从头到尾渐暗）
    for (var k = snake.length - 1; k >= 0; k--) {
      var seg = snake[k];
      var pad = Math.max(1.5, cell * 0.08);
      var rr = Math.max(3, cell * 0.18);
      var ratio = snake.length > 1 ? k / (snake.length - 1) : 0;
      var alpha = 0.50 + (1 - ratio) * 0.45;
      ctx.fillStyle = k === 0 ? '#b6ffe0' : 'rgba(79,227,165,' + alpha.toFixed(2) + ')';
      roundRect(ctx, seg.x * cell + pad, seg.y * cell + pad, cell - pad * 2, cell - pad * 2, rr);
      ctx.fill();
    }
    // 蛇头眼睛（按方向）
    if (snake.length) {
      var h = snake[0];
      var hx = (h.x + 0.5) * cell, hy = (h.y + 0.5) * cell;
      var ex = dir.x * cell * 0.13, ey = dir.y * cell * 0.13;
      var px = -dir.y * cell * 0.15, py = dir.x * cell * 0.15;
      ctx.fillStyle = '#0b2a20';
      ctx.beginPath(); ctx.arc(hx + ex + px, hy + ey + py, cell * 0.075, 0, Math.PI * 2); ctx.fill();
      ctx.beginPath(); ctx.arc(hx + ex - px, hy + ey - py, cell * 0.075, 0, Math.PI * 2); ctx.fill();
    }
  }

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

  // ------------------------------------------------------------------ 开始/控制按钮
  function handleStartClick() {
    var now = nowMs();
    if (!(state === 'idle' || state === 'result' || state === 'aborted')) return;
    if (bridge) {
      if (!nativeReady) {
        readyHint = '尚未就绪，请先连接啵啵贝并停止声控采集';
        updateUi(now);
        return;
      }
      var res = '贪吃蛇启动失败';
      try { res = String(bridge.snakeStart()); } catch (e) { res = '贪吃蛇启动失败：' + e; }
      if (res !== 'OK') {
        readyHint = res || '暂时无法开始贪吃蛇';
        updateUi(now);
        return;
      }
      readConfigFromBridge();
    } else {
      updateCfgSummary();
    }
    lastFrameReal = now;
    startRound(now);
  }

  btnStart.addEventListener('click', handleStartClick);
  btnMolt.addEventListener('click', function () { startMolt(nowMs()); });
  btnEmergency.addEventListener('click', emergencyAction);

  // 页面隐藏 / 失去焦点：立即归零并中止（规则书第 10 节）
  document.addEventListener('visibilitychange', function () {
    if (document.hidden && isRoundActive()) abortRound('页面隐藏', nowMs());
  });
  window.addEventListener('blur', function () {
    if (isRoundActive() && !manualMode) abortRound('失去焦点', nowMs());
  });

  // ------------------------------------------------------------------ 原生桥 API
  window.BoboSnake = {
    setReady: function (ready, message) {
      nativeReady = !!ready;
      if (typeof message === 'string' && message.length) readyHint = message;
      updateUi(nowMs());
    },
    setConfig: function (json) {
      try { cfg = normalizeCfg(typeof json === 'string' ? JSON.parse(json) : json); } catch (e) { /* ignore */ }
      updateCfgSummary();
      updateUi(nowMs());
    },
    forceStop: function (reason) {
      var now = nowMs();
      if (isRoundActive()) {
        abortRound(reason || '原生已强制停止', now);
      } else {
        // 页面离开后回到干净等待态（保留 nativeReady 状态，原生会重新推送）
        state = 'idle';
        result = null;
        molt = null; burst = null; transient = null; vibrationPulse = null;
        periodicNextAt = null; iceNextAt = null;
        out = { s: 0, v: 0, e: 0 };
        lastSent = { s: 0, v: 0, e: 0 };
        updateUi(now);
        draw(now);
      }
    },
    getState: function () { return snapshot(nowMs()); }
  };

  function snapshot(now) {
    return {
      state: state,
      tierIdx: tierIdx,
      tierName: TIERS[tierIdx].name,
      len: snake.length,
      red: counts.red, gold: counts.gold, ice: counts.ice,
      gameClock: gameClock,
      snake: snake.map(function (s) { return { x: s.x, y: s.y }; }),
      dir: { x: dir.x, y: dir.y },
      redFruit: red ? { x: red.x, y: red.y } : null,
      goldFruit: gold ? { x: gold.x, y: gold.y } : null,
      iceFruit: ice ? { x: ice.x, y: ice.y } : null,
      out: { s: out.s, v: out.v, e: out.e },
      lastSent: { s: lastSent.s, v: lastSent.v, e: lastSent.e },
      result: result,
      nativeReady: nativeReady,
      cfg: { dSuction: cfg.dSuction, pSuction: cfg.pSuction, dVibration: cfg.dVibration, pVibration: cfg.pVibration, cElectric: cfg.cElectric, electricEnabled: cfg.electricEnabled, penaltySeconds: cfg.penaltySeconds }
    };
  }

  // 测试/验收钩子（仅在 #test 或 manualMode 模式下使用；不影响正常玩法）
  if (window.__snakeManual) {
    window.BoboSnake.__test = {
      advance: function (ms) {
        var remain = ms;
        while (remain > 0) {
          var d = Math.min(10, remain);
          testClock += d;
          remain -= d;
          updateFrame(d);
        }
      },
      setClock: function (ms) { testClock = ms; },
      setFreeze: function (f) { testFreezeMovement = !!f; },
      snapshot: function () { return snapshot(nowMs()); },
      setConfig: function (c) { cfg = normalizeCfg(c); updateCfgSummary(); },
      setSnake: function (cells, direction) {
        snake = cells.map(function (s) { return { x: s[0], y: s[1] }; });
        dir = { x: direction[0], y: direction[1] };
        dirQueue = [];
        tierIdx = tierForLength(snake.length);
        periodicNextAt = TIERS[tierIdx].slow ? gameClock + TIERS[tierIdx].slow.intervalMs : null;
        if (tierIdx < 2) { ice = null; iceNextAt = null; } else if (iceNextAt === null && !ice) { iceNextAt = gameClock + 8000; }
      },
      setSnakeLength: function (len) {
        var cells = [];
        // 从 (2, 18) 开始沿底行向 → 右，再向上蛇形排列，保证合法且头尾不重叠（len <= 100）。
        var x = 2, y = 18, goingRight = true;
        for (var i = 0; i < len; i++) {
          cells.push([x, y]);
          if (goingRight) { if (x >= 18) { goingRight = false; y -= 1; } else x += 1; }
          else { if (x <= 2) { goingRight = true; y -= 1; } else x -= 1; }
        }
        // 头在 cells[0]；让身体方向朝向下一格。这里给一个保守方向：若头右侧有空间向右，否则向上。
        snake = cells.map(function (c) { return { x: c[0], y: c[1] }; });
        dir = { x: 1, y: 0 };
        dirQueue = [];
        tierIdx = tierForLength(snake.length);
        periodicNextAt = TIERS[tierIdx].slow ? gameClock + TIERS[tierIdx].slow.intervalMs : null;
        if (tierIdx >= 2) { ice = null; iceNextAt = gameClock + 8000; } else { ice = null; iceNextAt = null; }
      },
      setFruit: function (kind, x, y) {
        if (kind === 'red') red = x === null ? null : { x: x, y: y };
        else if (kind === 'gold') gold = x === null ? null : { x: x, y: y, expiresAt: gameClock + 6000 };
        else if (kind === 'ice') ice = x === null ? null : { x: x, y: y, expiresAt: gameClock + 6000 };
      },
      start: function () { startRound(nowMs()); },
      // 模拟“吃到一颗水果”：先补一节模拟新头（+1），再走正式水果结算逻辑。
      // 红果 +1；金果 eatGold 再复制一节尾（净 +2）；冰莓 eatIce 再弹出 4 节（净 -3）。
      forceFruit: function (kind) {
        if (state !== 'playing') return false;
        var tail = snake[snake.length - 1];
        if (!tail) return false;
        if (kind !== 'red' && kind !== 'gold' && kind !== 'ice') return false;
        snake.push({ x: tail.x, y: tail.y });
        var now = nowMs();
        if (kind === 'red') { red = null; eatRed(now); }
        else if (kind === 'gold') { gold = null; eatGold(now); }
        else { ice = null; eatIce(now); }
        return true;
      },
      molt: function () { startMolt(nowMs()); },
      emergency: function () { emergencyAction(); },
      crash: function () { crash(nowMs()); },
      forceBurstEnd: function () { if (burst) endBurst(burst.startReal + burst.rampMs + burst.Tms + 1); },
      forceSequence: function (dx, dy) { dir = { x: dx, y: dy }; dirQueue = []; },
      press: function (dirName) { var d = DIR_MAP[dirName]; if (d) queueDirection(d[0], d[1]); },
      pressKey: function (key) { handleKey({ key: key, preventDefault: function () {} }); }
    };
  }

  // 初始化
  updateCfgSummary();
  updateUi(nowMs());
  draw(nowMs());
  if (!manualMode) {
    lastFrameReal = nowMs();
    requestAnimationFrame(frame);
  }
})();
