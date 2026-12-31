/*
 * 消消乐：回甘（规则书 v1 · 啵啵贝 Pro 适配版）
 * 8×8 五色三消 + 特殊糖（横/竖线糖、炸弹、彩虹糖）+ 糖度 H / 累计回甘 G / 封罐 / 溢罐爆表 / 强制冷却 60s。
 * 原生桥：getMatch3Config / match3Start / match3Output(s,v,e) / match3Stop；原生在离开/失焦/断连/退后台时归零并中止。
 *
 * 规则书未指定的实现约定（便于可重复验证）：
 *  - 糖度底噪呼吸：标称值 ±3 个百分点 × sin(2πt/4s)，钳制 [0,D吸]；H=0 且无存货加成时为 0。
 *  - 底噪变化（消除/释放/焦糖超时/特殊糖数量变化）在 0.8s 内平滑过渡到新标称底噪。
 *  - 封罐浪：缓升 20% → 峰值平台 55% → 缓落 25%（落至 15%×D吸），随后 4s 余韵渐隐到 0。
 *  - 特殊糖释放浪：0.2s 升至峰值 → 保持到 75% → 最后 25% 落到当前底噪；时长 = 基础时长×r/额定值（≥0.3s）。
 *  - 合奏上涌 0.8s：当前标称底噪半正弦到 100%×D吸再回落。
 *  - 里程碑上涌 0.8s：标称底噪半正弦到 min(D吸, 标称底噪+15%×D吸) 再回落；释放/合奏播放期间跳过。
 *  - 特殊糖生成锚点：优先用玩家移动糖的落点格（若在匹配组内）；连锁自动匹配时用形状自然中心/交叉点。
 *  - 彩虹糖被普通糖交换引爆：清除自身+该普通糖同色全部普通糖；被其他特殊糖波及或彩虹互交：场内数量最多的普通糖颜色，并列按 红→黄→蓝→绿→紫。
 *  - 焦糖模式待机 10s 未操作：H+2（按 +1、+1 检查里程碑与溢罐；溢罐时“本可封罐时长”取加糖前 H），震动 0.4s 50%×D震，计时重置 10s。
 *  - 无可行普通交换时自动重排普通糖（特殊糖留在原位），不产生 H/G/输出事件。
 */
(function () {
  'use strict';

  var bridge = window.AndroidGame || null;
  var COLS = 8, ROWS = 8, COLORS = 5;
  var COLORS_HEX = ['#ff5c7a', '#ffd166', '#5cc8ff', '#4fe3a5', '#b69cff'];
  var COLOR_NAMES = ['红', '黄', '蓝', '绿', '紫'];
  var SPECIALS = {
    lineH: { rated: 15, baseMs: 1500, peakPct: 85, name: '横线糖' },
    lineV: { rated: 15, baseMs: 1500, peakPct: 85, name: '竖线糖' },
    bomb: { rated: 25, baseMs: 2000, peakPct: 100, name: '炸弹' },
    rainbow: { rated: 40, baseMs: 3000, peakPct: 100, name: '彩虹糖' }
  };
  var COOLDOWN_MS = 60000;
  var AFTERGLOW_MS = 4000;
  var DEFAULT_CFG = { dSuction: 20, pSuction: 45, dVibration: 30, pVibration: 70, cElectric: 0, electricEnabled: false, inventoryBonus: false, caramelMode: false };
  var cfg = normalizeCfg(DEFAULT_CFG);

  var $ = function (id) { return document.getElementById(id); };
  var canvas = $('m3Board');
  var ctx = canvas.getContext('2d');
  var hBadgeEl = $('hBadge'), hValEl = $('hVal'), gValEl = $('gVal'), totalValEl = $('totalVal'), outValEl = $('outVal');
  var potFillEl = $('potFill');
  var overlayEl = $('m3Overlay'), ovTitleEl = $('ovTitle'), ovSubEl = $('ovSub'), ovCountdownEl = $('ovCountdown');
  var statusTextEl = $('m3Status'), cfgSummaryEl = $('m3Cfg');
  var btnStart = $('btnM3Start'), btnSeal = $('btnM3Seal'), btnPause = $('btnM3Pause'), btnEmergency = $('btnM3Emergency');

  var manualMode = !!window.__match3Manual;
  var testClock = 0;
  var testNoShuffle = false;

  var state = 'idle'; // idle | waiting | settling | paused | resuming | sealing | bursting | cooldown | result | aborted
  var board = [];
  var H = 0, G = 0;
  var selected = null;
  var nextSpecialId = 1;
  var playerHandBatch = 0;
  var waveCurrent = null, wavePending = [], releaseScheduled = false;
  var vibCurrent = null, vibQueue = [];
  var transient = null;
  var baseTrans = null;
  var paused = null, resumeStartReal = 0;
  var seal = null, burst = null, cooldownStartReal = 0;
  var result = null;
  var caramelRemainingMs = 0;
  var out = { s: 0, v: 0, e: 0 };
  var lastSent = { s: 0, v: 0, e: 0 };
  var lastSentReal = -1e12;
  var nativeReady = !bridge;
  var readyHint = '';
  var lastFrameReal = 0;

  // 视觉动画层：逻辑仍在同一帧内完成结算（账本/波形/测试口径不变），
  // 这里把每一步记录成快照序列后逐帧播放「换位 → 消除 → 掉落 → 连锁」。
  var ANIM = { swapMs: 90, bounceMs: 110, popMs: 210, blastMs: 280, dropMs: 250 };
  var anim = null; // { startReal, transitions: [{kind, from, to, durMs, startMs, meta}], totalMs }

  function nowMs() { return manualMode ? testClock : performance.now(); }
  function clamp(x, lo, hi) { if (!isFinite(x)) return lo; return Math.min(hi, Math.max(lo, x)); }
  function smooth(x) { x = clamp(x, 0, 1); return x * x * (3 - 2 * x); }
  function easeOutCubic(x) { x = clamp(x, 0, 1); return 1 - Math.pow(1 - x, 3); }
  function easeOutBack(x) {
    x = clamp(x, 0, 1);
    var c1 = 1.35, c3 = c1 + 1;
    return 1 + c3 * Math.pow(x - 1, 3) + c1 * Math.pow(x - 1, 2);
  }
  function hash01(a, b, c) {
    var v = Math.sin(a * 127.1 + b * 311.7 + c * 74.7) * 43758.5453;
    return v - Math.floor(v);
  }
  function key(x, y) { return x + ',' + y; }
  function isNormal(c) { return !!c && c.special === undefined && c.color !== undefined; }
  function isSpecial(c) { return !!c && c.special !== undefined; }
  function makeNormal(color) { return { color: color }; }
  function makeSpecial(type) { return { special: type, id: nextSpecialId++ }; }

  // ------------------------------------------------------------------ 动画时间线
  function snapshotGrid() {
    var g = [];
    for (var y = 0; y < ROWS; y++) g.push(board[y] ? board[y].slice() : []);
    return g;
  }
  function clearAnim() { anim = null; }
  function addAnim(now, kind, from, to, durMs, meta) {
    if (!anim) anim = { startReal: now, transitions: [], totalMs: 0, startH: H, startG: G };
    anim.transitions.push({
      kind: kind, from: from, to: to, durMs: durMs,
      startMs: anim.totalMs, meta: meta || {}
    });
    anim.totalMs += durMs;
  }
  function pruneAnim(now) {
    if (anim && now - anim.startReal >= anim.totalMs) anim = null;
  }
  function animActive(now) {
    return !!anim && now - anim.startReal < anim.totalMs;
  }
  function activeTransition(now) {
    if (!anim) return null;
    var elapsed = now - anim.startReal;
    if (elapsed < 0 || elapsed >= anim.totalMs) return null;
    for (var i = 0; i < anim.transitions.length; i++) {
      var tr = anim.transitions[i];
      if (elapsed < tr.startMs + tr.durMs) {
        return { tr: tr, p: clamp((elapsed - tr.startMs) / tr.durMs, 0, 1), elapsed: elapsed };
      }
    }
    return null;
  }
  function displayHG(now) {
    if (!anim || now - anim.startReal >= anim.totalMs) return { h: H, g: G };
    var elapsed = now - anim.startReal;
    var dh = anim.startH, dg = anim.startG;
    for (var i = 0; i < anim.transitions.length; i++) {
      var tr = anim.transitions[i];
      if (elapsed < tr.startMs) break;
      if (tr.meta && tr.meta.hTo !== undefined) { dh = tr.meta.hTo; dg = tr.meta.gTo; }
    }
    return { h: dh, g: dg };
  }
  function gridPositions(grid) {
    var m = new Map();
    for (var y = 0; y < ROWS; y++) for (var x = 0; x < COLS; x++) {
      if (grid[y] && grid[y][x]) m.set(grid[y][x], { x: x, y: y });
    }
    return m;
  }

  function normalizeCfg(raw) {
    raw = raw || {};
    var ds = clamp(parseFloat(raw.dSuction), 1, 100); if (!isFinite(ds)) ds = DEFAULT_CFG.dSuction;
    var ps = clamp(parseFloat(raw.pSuction), ds, 100); if (!isFinite(ps)) ps = Math.max(ds, DEFAULT_CFG.pSuction);
    var dv = clamp(parseFloat(raw.dVibration), 1, 100); if (!isFinite(dv)) dv = DEFAULT_CFG.dVibration;
    var pv = clamp(parseFloat(raw.pVibration), dv, 100); if (!isFinite(pv)) pv = Math.max(dv, DEFAULT_CFG.pVibration);
    var ce = clamp(parseFloat(raw.cElectric), 0, 100); if (!isFinite(ce)) ce = 0;
    return {
      dSuction: Math.round(ds), pSuction: Math.round(ps), dVibration: Math.round(dv), pVibration: Math.round(pv),
      cElectric: Math.round(ce), electricEnabled: !!raw.electricEnabled,
      inventoryBonus: !!raw.inventoryBonus, caramelMode: !!raw.caramelMode
    };
  }

  function readConfigFromBridge() {
    if (bridge && typeof bridge.getMatch3Config === 'function') {
      try { cfg = normalizeCfg(JSON.parse(String(bridge.getMatch3Config()))); } catch (e) { /* keep previous */ }
    }
    updateCfgSummary();
  }

  function updateCfgSummary() {
    if (!cfgSummaryEl) return;
    cfgSummaryEl.textContent = 'D吸 ' + cfg.dSuction + ' · P吸 ' + cfg.pSuction + ' · D震 ' + cfg.dVibration + ' · P震 ' + cfg.pVibration +
      ' · C电 ' + (cfg.electricEnabled ? cfg.cElectric : '关') + ' · ' + (cfg.caramelMode ? '焦糖' : '慢品') +
      (cfg.inventoryBonus ? ' · 存货+' : '');
  }

  function specialCountOnBoard() {
    var n = 0;
    for (var y = 0; y < ROWS; y++) for (var x = 0; x < COLS; x++) if (isSpecial(board[y][x])) n++;
    return n;
  }
  function bonusPct() { return cfg.inventoryBonus ? 5 * Math.min(specialCountOnBoard(), 3) : 0; }
  function nominalPct() { return clamp(H + bonusPct(), 0, 100); }
  function nominalRaw() { return cfg.dSuction * nominalPct() / 100; }

  function baselineRaw(now) {
    var n = nominalPct();
    if (n <= 0) return 0;
    return cfg.dSuction * clamp(n + 3 * Math.sin(2 * Math.PI * now / 4000), 0, 100) / 100;
  }
  function computeBaseline(now) {
    var target = baselineRaw(now);
    if (baseTrans) {
      var p = (now - baseTrans.startReal) / 800;
      if (p >= 1) { baseTrans = null; return target; }
      return baseTrans.from + (target - baseTrans.from) * smooth(p);
    }
    return target;
  }
  function beginBaselineTransition(now) {
    var cur = computeBaseline(now);
    baseTrans = { startReal: now, from: cur };
  }

  // ------------------------------------------------------------------ 波形 / 震动队列
  function enqueueRelease(type, r, now) {
    var info = SPECIALS[type];
    if (!info || r <= 0) return;
    var durMs = Math.max(300, Math.round(info.baseMs * r / info.rated));
    if (releaseScheduled) wavePending.push({ kind: 'ensemble', durMs: 800 });
    wavePending.push({ kind: 'release', durMs: durMs, peakPct: info.peakPct, specialType: type, startS: null });
    releaseScheduled = true;
    transient = null; // 释放浪/合奏优先级高于里程碑
    if (!waveCurrent) startNextWave(now);
  }
  function startNextWave(now) {
    if (waveCurrent || !wavePending.length) return;
    waveCurrent = wavePending.shift();
    waveCurrent.startReal = now;
    waveCurrent.startS = null;
  }
  function advanceWaves(now) {
    var guard = 0;
    while (waveCurrent && now - waveCurrent.startReal >= waveCurrent.durMs && guard++ < 200) {
      var end = waveCurrent.startReal + waveCurrent.durMs;
      waveCurrent = null;
      if (wavePending.length) {
        waveCurrent = wavePending.shift();
        waveCurrent.startReal = end;
        waveCurrent.startS = null;
      } else {
        releaseScheduled = false;
        break;
      }
    }
  }
  function hasReleaseActivity() { return !!waveCurrent || wavePending.length > 0; }

  function enqueueVibration(durMs, levelPct, now) {
    vibQueue.push({ durMs: durMs, levelPct: levelPct });
    if (!vibCurrent) startNextVib(now);
  }
  function startNextVib(now) {
    if (!vibQueue.length) { vibCurrent = null; return; }
    var v = vibQueue.shift();
    vibCurrent = { startReal: now, durMs: v.durMs, levelRaw: Math.round(v.levelPct * cfg.dVibration / 100) };
  }
  function advanceVib(now) {
    var guard = 0;
    while (vibCurrent && now - vibCurrent.startReal >= vibCurrent.durMs && guard++ < 200) {
      var end = vibCurrent.startReal + vibCurrent.durMs;
      vibCurrent = null;
      if (vibQueue.length) {
        var v = vibQueue.shift();
        vibCurrent = { startReal: end, durMs: v.durMs, levelRaw: Math.round(v.levelPct * cfg.dVibration / 100) };
      } else break;
    }
  }
  function hasVibActivity() { return !!vibCurrent || vibQueue.length > 0; }
  function vibrationAt(now) {
    if (!vibCurrent) return 0;
    var e = now - vibCurrent.startReal;
    return (e >= 0 && e < vibCurrent.durMs) ? vibCurrent.levelRaw : 0;
  }

  function triggerMilestone(now, threshold) {
    if (hasReleaseActivity()) return;
    var base = nominalRaw();
    var peak = Math.min(cfg.dSuction, base + 0.15 * cfg.dSuction);
    transient = { kind: 'milestone', startReal: now, durMs: 800, baseRaw: base, peakRaw: peak, threshold: threshold };
  }
  function checkMilestones(oldH, newH, now) {
    if (newH <= oldH) return;
    var thresholds = [25, 50, 75];
    for (var i = 0; i < thresholds.length; i++) {
      if (oldH < thresholds[i] && newH >= thresholds[i]) triggerMilestone(now, thresholds[i]);
    }
  }

  function sealForH(h) {
    if (h <= 19) return { durMs: 1000, peakPct: 50 };
    if (h <= 39) return { durMs: 2000, peakPct: 70 };
    if (h <= 59) return { durMs: 3000, peakPct: 85 };
    if (h <= 79) return { durMs: 4500, peakPct: 100 };
    return { durMs: 6000, peakPct: 100 };
  }
  function burstForG(g) {
    if (g < 50) return 6;
    if (g < 100) return 8;
    if (g < 150) return 10;
    if (g < 200) return 12;
    return 15;
  }

  // ------------------------------------------------------------------ 棋盘基础
  function randColor() { return Math.floor(Math.random() * COLORS); }
  function dropAndRefill() {
    for (var x = 0; x < COLS; x++) {
      var write = ROWS - 1;
      for (var y = ROWS - 1; y >= 0; y--) {
        if (board[y][x]) {
          if (write !== y) { board[write][x] = board[y][x]; board[y][x] = null; }
          write--;
        }
      }
      for (var yy = write; yy >= 0; yy--) board[yy][x] = makeNormal(randColor());
    }
  }

  function findRuns() {
    var runsH = [], runsV = [], matched = {};
    for (var y = 0; y < ROWS; y++) {
      var x = 0;
      while (x < COLS) {
        var c = board[y][x];
        if (!isNormal(c)) { x++; continue; }
        var x2 = x + 1;
        while (x2 < COLS && isNormal(board[y][x2]) && board[y][x2].color === c.color) x2++;
        if (x2 - x >= 3) {
          var cells = [];
          for (var i = x; i < x2; i++) { cells.push({ x: i, y: y }); matched[key(i, y)] = true; }
          runsH.push({ color: c.color, dir: 'H', cells: cells });
        }
        x = x2;
      }
    }
    for (var x = 0; x < COLS; x++) {
      var y = 0;
      while (y < ROWS) {
        var c2 = board[y][x];
        if (!isNormal(c2)) { y++; continue; }
        var y2 = y + 1;
        while (y2 < ROWS && isNormal(board[y2][x]) && board[y2][x].color === c2.color) y2++;
        if (y2 - y >= 3) {
          var cells2 = [];
          for (var j = y; j < y2; j++) { cells2.push({ x: x, y: j }); matched[key(x, j)] = true; }
          runsV.push({ color: c2.color, dir: 'V', cells: cells2 });
        }
        y = y2;
      }
    }
    return { runsH: runsH, runsV: runsV, matched: matched };
  }

  function getMatchGroups() {
    var r = findRuns();
    var runs = r.runsH.concat(r.runsV);
    if (!runs.length) return [];
    var parent = [];
    for (var i = 0; i < runs.length; i++) parent[i] = i;
    function find(a) { while (parent[a] !== a) { parent[a] = parent[parent[a]]; a = parent[a]; } return a; }
    function union(a, b) { a = find(a); b = find(b); if (a !== b) parent[b] = a; }
    for (var a = 0; a < runs.length; a++) {
      var setA = {};
      runs[a].cells.forEach(function (c) { setA[key(c.x, c.y)] = true; });
      for (var b = a + 1; b < runs.length; b++) {
        if (runs[a].color !== runs[b].color) continue;
        for (var k = 0; k < runs[b].cells.length; k++) {
          if (setA[key(runs[b].cells[k].x, runs[b].cells[k].y)]) { union(a, b); break; }
        }
      }
    }
    var comps = {};
    for (var ci = 0; ci < runs.length; ci++) {
      var root = find(ci);
      if (!comps[root]) comps[root] = { color: runs[ci].color, runs: [], cells: [], cellSet: {} };
      comps[root].runs.push(runs[ci]);
      runs[ci].cells.forEach(function (c) { if (!comps[root].cellSet[key(c.x, c.y)]) { comps[root].cellSet[key(c.x, c.y)] = true; comps[root].cells.push({ x: c.x, y: c.y }); } });
    }
    return Object.keys(comps).map(function (k) { return comps[k]; });
  }

  function chooseSpecialForGroup(group, movedCells) {
    var runs = group.runs;
    var maxLen = 0;
    runs.forEach(function (r) { if (r.cells.length > maxLen) maxLen = r.cells.length; });
    var type = null, natural = null;
    if (maxLen >= 5) {
      type = 'rainbow';
      var best = null;
      runs.forEach(function (r) { if (r.cells.length === maxLen && (!best || r.dir === 'H')) best = r; });
      natural = best.cells[Math.floor(best.cells.length / 2)];
    } else {
      var inter = null;
      for (var i = 0; i < runs.length && !inter; i++) {
        if (runs[i].dir !== 'H') continue;
        for (var j = 0; j < runs.length && !inter; j++) {
          if (runs[j].dir !== 'V') continue;
          for (var a = 0; a < runs[i].cells.length && !inter; a++) {
            for (var b = 0; b < runs[j].cells.length; b++) {
              if (runs[i].cells[a].x === runs[j].cells[b].x && runs[i].cells[a].y === runs[j].cells[b].y) { inter = { x: runs[i].cells[a].x, y: runs[i].cells[a].y }; break; }
            }
          }
        }
      }
      if (inter) { type = 'bomb'; natural = inter; }
      else {
        var four = null;
        runs.forEach(function (r) { if (!four && r.cells.length >= 4) four = r; });
        if (four) { type = four.dir === 'H' ? 'lineH' : 'lineV'; natural = four.cells[Math.floor(four.cells.length / 2)]; }
      }
    }
    if (!type) return null;
    var anchor = null;
    if (movedCells) {
      for (var m = 0; m < movedCells.length; m++) {
        if (group.cellSet[key(movedCells[m].x, movedCells[m].y)]) { anchor = movedCells[m]; break; }
      }
    }
    if (!anchor) anchor = natural;
    return { x: anchor.x, y: anchor.y, type: type };
  }

  function hasPossibleMove() {
    function matchedAny() { var r = findRuns(); return Object.keys(r.matched).length > 0; }
    for (var y = 0; y < ROWS; y++) {
      for (var x = 0; x < COLS; x++) {
        var a = board[y][x];
        if (!a) continue;
        var dirs = [[1, 0], [0, 1]];
        for (var d = 0; d < dirs.length; d++) {
          var nx = x + dirs[d][0], ny = y + dirs[d][1];
          if (nx >= COLS || ny >= ROWS) continue;
          var b = board[ny][nx];
          if (!b) continue;
          if (isSpecial(a) || isSpecial(b)) return true;
          board[y][x] = b; board[ny][nx] = a;
          var ok = matchedAny();
          board[y][x] = a; board[ny][nx] = b;
          if (ok) return true;
        }
      }
    }
    return false;
  }

  function generateBoardKeepSpecials() {
    var keep = [];
    for (var y = 0; y < ROWS; y++) {
      keep[y] = [];
      for (var x = 0; x < COLS; x++) keep[y][x] = (board[y] && isSpecial(board[y][x])) ? board[y][x] : null;
    }
    for (var attempt = 0; attempt < 80; attempt++) {
      board = [];
      for (var yy = 0; yy < ROWS; yy++) {
        board[yy] = [];
        for (var xx = 0; xx < COLS; xx++) {
          if (keep[yy][xx]) { board[yy][xx] = keep[yy][xx]; continue; }
          var order = [0, 1, 2, 3, 4];
          for (var i = order.length - 1; i > 0; i--) { var j = Math.floor(Math.random() * (i + 1)); var t = order[i]; order[i] = order[j]; order[j] = t; }
          var chosen = order[0];
          for (var oi = 0; oi < order.length; oi++) {
            var c = order[oi];
            var badH = xx >= 2 && isNormal(board[yy][xx - 1]) && isNormal(board[yy][xx - 2]) && board[yy][xx - 1].color === c && board[yy][xx - 2].color === c;
            var badV = yy >= 2 && isNormal(board[yy - 1][xx]) && isNormal(board[yy - 2][xx]) && board[yy - 1][xx].color === c && board[yy - 2][xx].color === c;
            if (!badH && !badV) { chosen = c; break; }
          }
          board[yy][xx] = makeNormal(chosen);
        }
      }
      var r = findRuns();
      if (r.runsH.length === 0 && r.runsV.length === 0 && hasPossibleMove()) return;
    }
  }

  function startRound(now) {
    H = 0; G = 0; selected = null; nextSpecialId = 1;
    playerHandBatch = 0;
    waveCurrent = null; wavePending = []; releaseScheduled = false;
    vibCurrent = null; vibQueue = [];
    transient = null; baseTrans = null;
    paused = null; seal = null; burst = null; result = null; cooldownStartReal = 0;
    clearAnim();
    out = { s: 0, v: 0, e: 0 }; lastSent = { s: 0, v: 0, e: 0 }; lastSentReal = now;
    board = [];
    generateBoardKeepSpecials();
    state = 'waiting';
    caramelRemainingMs = cfg.caramelMode ? 10000 : 0;
    sendOutput(now, true);
    updateUi(now);
  }

  // ------------------------------------------------------------------ 糖度
  function addOneSugar(now, preHOverride) {
    var fromCur = computeBaseline(now);
    var prev = H;
    H++;
    baseTrans = { startReal: now, from: fromCur };
    if (H > 100) {
      triggerOverflow(now, preHOverride !== undefined ? preHOverride : prev);
      return false;
    }
    checkMilestones(prev, H, now);
    return true;
  }

  function triggerOverflow(now, preH) {
    if (state === 'bursting' || state === 'cooldown') return;
    var T = burstForG(G);
    var could = sealForH(preH).durMs / 1000;
    waveCurrent = null; wavePending = []; releaseScheduled = false;
    vibCurrent = null; vibQueue = [];
    transient = null; paused = null; seal = null;
    clearAnim();
    burst = {
      startReal: now, rampMs: 250, Tms: T * 1000, startS: out.s, startV: out.v,
      pS: cfg.pSuction, pV: cfg.pVibration, cElectric: cfg.cElectric, electricEnabled: !!cfg.electricEnabled, tSec: T
    };
    result = { type: 'burst', G: G, couldSealSec: could, burstSec: T, preH: preH };
    state = 'bursting';
    sendOutput(now, true);
    updateUi(now);
  }

  // ------------------------------------------------------------------ 特殊糖引爆
  function mostCommonColor() {
    var counts = [0, 0, 0, 0, 0];
    for (var y = 0; y < ROWS; y++) for (var x = 0; x < COLS; x++) { var c = board[y][x]; if (isNormal(c)) counts[c.color]++; }
    var best = -1, bestN = 0;
    for (var i = 0; i < COLORS; i++) { if (counts[i] > bestN) { bestN = counts[i]; best = i; } }
    return best;
  }

  function collectBlast(e, type, targetColor) {
    var cells = [], seen = {};
    function add(x, y) { if (x < 0 || x >= COLS || y < 0 || y >= ROWS) return; var k = key(x, y); if (seen[k]) return; seen[k] = true; cells.push({ x: x, y: y }); }
    if (type === 'lineH') { for (var x = 0; x < COLS; x++) add(x, e.y); }
    else if (type === 'lineV') { for (var y = 0; y < ROWS; y++) add(e.x, y); }
    else if (type === 'bomb') { for (var yy = e.y - 1; yy <= e.y + 1; yy++) for (var xx = e.x - 1; xx <= e.x + 1; xx++) add(xx, yy); }
    else if (type === 'rainbow') {
      if (isSpecial(board[e.y][e.x]) && board[e.y][e.x].id === e.id) add(e.x, e.y);
      var color = targetColor;
      if (color === null || color === undefined) color = mostCommonColor();
      if (color >= 0) {
        for (var y2 = 0; y2 < ROWS; y2++) for (var x2 = 0; x2 < COLS; x2++) {
          var c = board[y2][x2];
          if (isNormal(c) && c.color === color) add(x2, y2);
        }
      }
    }
    return cells;
  }

  function processDetonationQueue(queue, now) {
    var detonated = {}, queuedIds = {};
    queue.forEach(function (e) { if (e.id) queuedIds[e.id] = true; });
    while (queue.length) {
      if (state === 'bursting') return;
      var e = queue.shift();
      if (e.id && detonated[e.id]) continue;
      if (e.id) detonated[e.id] = true;
      var type = e.type;
      var info = SPECIALS[type];
      if (!info) continue;
      var beforeClear = snapshotGrid();
      var clearedCount = 0;
      // 1) 先释放
      var r = Math.min(info.rated, H);
      if (r > 0) {
        var baseFrom = computeBaseline(now);
        H -= r; G += r;
        baseTrans = { startReal: now, from: baseFrom };
        enqueueRelease(type, r, now);
      }
      // 2) 再清场（逐颗 +1、逐颗检查溢罐）
      var cells = collectBlast(e, type, e.targetColor);
      for (var i = 0; i < cells.length; i++) {
        var x = cells[i].x, y = cells[i].y;
        var cell = board[y][x];
        if (!cell) continue;
        if (isSpecial(cell) && cell.id && !detonated[cell.id] && !queuedIds[cell.id]) {
          queuedIds[cell.id] = true;
          queue.push({ x: x, y: y, type: cell.special, id: cell.id, targetColor: null });
        }
        board[y][x] = null;
        if (!addOneSugar(now)) return; // 溢罐：立即中止
        clearedCount++;
      }
      beginBaselineTransition(now);
      addAnim(now, 'blast', beforeClear, snapshotGrid(), ANIM.blastMs, {
        type: type, origin: { x: e.x, y: e.y }, cells: cells.slice(), r: r, removedCount: clearedCount,
        wave: true, hTo: H, gTo: G, scoreText: r > 0 ? ('回甘 +' + r) : '引爆'
      });
    }
    if (state === 'bursting') return;
    var beforeDrop = snapshotGrid();
    dropAndRefill();
    beginBaselineTransition(now);
    addAnim(now, 'drop', beforeDrop, snapshotGrid(), ANIM.dropMs, {});
    resolveNormalCascades([], now);
  }

  function resolveNormalCascades(movedFirst, now) {
    var moved = movedFirst || [];
    while (state !== 'bursting') {
      var beforeBatch = snapshotGrid();
      var groups = getMatchGroups();
      if (!groups.length) break;
      playerHandBatch++;
      var baselineBeforeBatch = computeBaseline(now);
      var removeKeys = {}, placements = [];
      for (var gi = 0; gi < groups.length; gi++) {
        var group = groups[gi];
        var spec = chooseSpecialForGroup(group, moved);
        if (spec) placements.push(spec);
        for (var ci = 0; ci < group.cells.length; ci++) {
          var cc = group.cells[ci];
          if (spec && cc.x === spec.x && cc.y === spec.y) continue;
          removeKeys[key(cc.x, cc.y)] = true;
        }
      }
      var keys = Object.keys(removeKeys).sort(function (a, b) {
        var pa = a.split(',').map(Number), pb = b.split(',').map(Number);
        return pa[1] !== pb[1] ? pa[1] - pb[1] : pa[0] - pb[0];
      });
      var removedCount = 0;
      for (var ki = 0; ki < keys.length; ki++) {
        var xy = keys[ki].split(',').map(Number);
        var cell = board[xy[1]][xy[0]];
        if (!isNormal(cell)) continue;
        board[xy[1]][xy[0]] = null;
        if (!addOneSugar(now)) return;
        removedCount++;
      }
      for (var pi = 0; pi < placements.length; pi++) {
        var p = placements[pi];
        if (isNormal(board[p.y][p.x])) board[p.y][p.x] = makeSpecial(p.type);
      }
      var afterPlacements = snapshotGrid();
      var animOrigin = moved.length ? { x: moved[0].x, y: moved[0].y } : { x: groups[0].cells[0].x, y: groups[0].cells[0].y };
      addAnim(now, 'pop', beforeBatch, afterPlacements, ANIM.popMs, {
        origin: animOrigin, removedCount: removedCount, batch: playerHandBatch,
        placements: placements.slice(), hTo: H, gTo: G,
        scoreText: '+' + removedCount + ' 糖度' + (playerHandBatch > 1 ? ' · 连锁 ×' + playerHandBatch : '')
      });
      if (placements.length) baseTrans = { startReal: now, from: baselineBeforeBatch };
      enqueueVibration(200, Math.min(90, 40 + 10 * (playerHandBatch - 1)), now);
      var beforeDrop = afterPlacements;
      dropAndRefill();
      addAnim(now, 'drop', beforeDrop, snapshotGrid(), ANIM.dropMs, {});
      moved = [];
    }
  }

  // ------------------------------------------------------------------ 玩家交换
  function adjacent(a, b) { return Math.abs(a.x - b.x) + Math.abs(a.y - b.y) === 1; }

  function attemptSwap(a, b, now) {
    if (state !== 'waiting') return false;
    if (!a || !b || !adjacent(a, b)) return false;
    var ca = board[a.y][a.x], cb = board[b.y][b.x];
    if (!ca || !cb) return false;
    var preGrid = snapshotGrid();
    var aSpec = isSpecial(ca) ? ca : null, bSpec = isSpecial(cb) ? cb : null;
    selected = null;
    if (!aSpec && !bSpec) {
      board[a.y][a.x] = cb; board[b.y][b.x] = ca;
      var swappedGrid = snapshotGrid();
      var r = findRuns();
      if (Object.keys(r.matched).length === 0) {
        board[a.y][a.x] = ca; board[b.y][b.x] = cb; // 无效交换：弹回，不扣步/不改变 H/无输出
        clearAnim();
        addAnim(now, 'swap', preGrid, swappedGrid, ANIM.swapMs, { valid: false });
        addAnim(now, 'bounce', swappedGrid, preGrid, ANIM.bounceMs, { valid: false });
        updateUi(now);
        return false;
      }
      clearAnim();
      addAnim(now, 'swap', preGrid, swappedGrid, ANIM.swapMs, { valid: true });
      state = 'settling';
      playerHandBatch = 0;
      resolveNormalCascades([{ x: b.x, y: b.y }, { x: a.x, y: a.y }], now);
    } else {
      board[a.y][a.x] = cb; board[b.y][b.x] = ca;
      clearAnim();
      addAnim(now, 'swap', preGrid, snapshotGrid(), ANIM.swapMs, { valid: true });
      state = 'settling';
      playerHandBatch = 0;
      var queue = [];
      if (aSpec) {
        queue.push({ x: b.x, y: b.y, type: aSpec.special, id: aSpec.id, targetColor: aSpec.special === 'rainbow' ? (isNormal(cb) ? cb.color : null) : undefined });
      }
      if (bSpec) {
        queue.push({ x: a.x, y: a.y, type: bSpec.special, id: bSpec.id, targetColor: bSpec.special === 'rainbow' ? (isNormal(ca) ? ca.color : null) : undefined });
      }
      processDetonationQueue(queue, now);
    }
    finishResolution(now);
    return true;
  }

  function finishResolution(now) {
    if (state === 'bursting') return;
    if (!testNoShuffle && !hasPossibleMove()) {
      generateBoardKeepSpecials();
      beginBaselineTransition(now);
    }
    if (!hasReleaseActivity() && !hasVibActivity() && !animActive(now)) {
      state = 'waiting';
      if (cfg.caramelMode) caramelRemainingMs = 10000;
    } else {
      state = 'settling';
    }
    updateUi(now);
  }

  // ------------------------------------------------------------------ 封罐 / 暂停 / 停止
  function sealAction(now) {
    if (state !== 'waiting') return;
    var s = sealForH(H);
    seal = { startReal: now, durMs: s.durMs, peakPct: s.peakPct, startS: out.s, totalMs: s.durMs + AFTERGLOW_MS, H_at: H, G_at: G };
    transient = null;
    clearAnim();
    selected = null;
    state = 'sealing';
    sendOutput(now, true);
    updateUi(now);
  }

  function finishSeal(now) {
    if (!seal) return;
    result = { type: 'seal', H: seal.H_at, G: seal.G_at, total: seal.H_at + seal.G_at, waveSec: seal.durMs / 1000 };
    seal = null;
    state = 'result';
    forceZeroAndStop(now);
    updateUi(now);
  }

  function pauseGame(now) {
    if (state !== 'waiting') return;
    paused = { startReal: now, startS: out.s, startV: out.v };
    transient = null;
    clearAnim();
    selected = null;
    state = 'paused';
    sendOutput(now, true);
    updateUi(now);
  }
  function resumeGame(now) {
    if (state !== 'paused') return;
    paused = null;
    resumeStartReal = now;
    state = 'resuming';
    sendOutput(now, true);
    updateUi(now);
  }
  function pauseAction(now) {
    if (state === 'waiting') pauseGame(now);
    else if (state === 'paused') resumeGame(now);
  }

  function abortRound(reason, now) {
    if (!isRoundActive()) return;
    now = nowMs();
    state = 'aborted';
    result = { type: 'abort', reason: reason || '用户中止' };
    waveCurrent = null; wavePending = []; releaseScheduled = false;
    vibCurrent = null; vibQueue = [];
    transient = null; paused = null; seal = null; burst = null; selected = null;
    clearAnim();
    out = { s: 0, v: 0, e: 0 }; lastSent = { s: 0, v: 0, e: 0 };
    if (bridge) {
      try { bridge.match3Output(0, 0, 0); } catch (e) { /* ignore */ }
      try { if (typeof bridge.match3Stop === 'function') bridge.match3Stop(); } catch (e) { /* ignore */ }
    }
    lastSentReal = now;
    updateUi(now);
  }
  function emergencyAction() {
    var now = nowMs();
    if (isRoundActive()) abortRound('紧急停止（X / 红色按钮）', now);
  }
  function isRoundActive() {
    return state === 'waiting' || state === 'settling' || state === 'paused' || state === 'resuming' ||
      state === 'sealing' || state === 'bursting' || state === 'cooldown';
  }

  function endBurst(now) {
    if (!burst || state !== 'bursting') return;
    burst = null;
    cooldownStartReal = now;
    state = 'cooldown';
    forceZeroAndStop(now);
    updateUi(now);
  }

  function handleCaramelTimeout(now) {
    if (state !== 'waiting' || !cfg.caramelMode) return;
    var preH = H;
    for (var i = 0; i < 2; i++) {
      if (!addOneSugar(now, preH)) return; // 溢罐由 triggerOverflow 处理（本可封罐取加糖前 H）
    }
    enqueueVibration(400, 50, now);
    caramelRemainingMs = 10000;
  }

  // ------------------------------------------------------------------ 输出计算
  function sealSuction(now) {
    var e = now - seal.startReal;
    if (e < seal.durMs) {
      var p = clamp(e / seal.durMs, 0, 1);
      var peak = seal.peakPct * cfg.dSuction / 100;
      var end = 0.15 * cfg.dSuction;
      if (p < 0.2) return seal.startS + (peak - seal.startS) * smooth(p / 0.2);
      if (p < 0.75) return peak;
      return peak + (end - peak) * smooth((p - 0.75) / 0.25);
    }
    var aft = e - seal.durMs;
    if (aft >= AFTERGLOW_MS) return 0;
    var pp = aft / AFTERGLOW_MS;
    return 0.15 * cfg.dSuction * (1 - pp) * (0.9 + 0.1 * Math.sin(2 * Math.PI * aft / AFTERGLOW_MS));
  }

  function computeSuckNormal(now) {
    if (waveCurrent) {
      if (waveCurrent.startS === null || waveCurrent.startS === undefined) waveCurrent.startS = out.s;
      var p = clamp((now - waveCurrent.startReal) / waveCurrent.durMs, 0, 1);
      if (waveCurrent.kind === 'ensemble') {
        var base = nominalRaw();
        return base + (cfg.dSuction - base) * Math.sin(Math.PI * p);
      }
      var peak = waveCurrent.peakPct * cfg.dSuction / 100;
      var start = waveCurrent.startS;
      var end = nominalRaw();
      if (p < 0.2) return start + (peak - start) * smooth(p / 0.2);
      if (p < 0.75) return peak;
      return peak + (end - peak) * smooth((p - 0.75) / 0.25);
    }
    if (transient) {
      var e = now - transient.startReal;
      if (e >= transient.durMs) { transient = null; }
      else {
        var pp = clamp(e / transient.durMs, 0, 1);
        var base2 = transient.baseRaw;
        return base2 + (transient.peakRaw - base2) * Math.sin(Math.PI * pp);
      }
    }
    return computeBaseline(now);
  }

  function computeOutputs(now) {
    if (state === 'waiting' || state === 'settling') {
      return { s: clamp(Math.round(computeSuckNormal(now)), 0, cfg.dSuction), v: clamp(Math.round(vibrationAt(now)), 0, cfg.dVibration), e: 0 };
    }
    if (state === 'paused') {
      var k = clamp(1 - (now - paused.startReal) / 1500, 0, 1);
      return { s: clamp(Math.round(paused.startS * k), 0, cfg.dSuction), v: clamp(Math.round(paused.startV * k), 0, cfg.dVibration), e: 0 };
    }
    if (state === 'resuming') {
      var rk = clamp((now - resumeStartReal) / 1000, 0, 1);
      return { s: clamp(Math.round(computeBaseline(now) * rk), 0, cfg.dSuction), v: 0, e: 0 };
    }
    if (state === 'sealing') {
      return { s: clamp(Math.round(sealSuction(now)), 0, cfg.dSuction), v: 0, e: 0 };
    }
    if (state === 'bursting' && burst) {
      var e = now - burst.startReal;
      var pS = burst.pS, pV = burst.pV;
      if (e < burst.rampMs) {
        var bk = clamp(e / burst.rampMs, 0, 1);
        return { s: clamp(Math.round(burst.startS + (pS - burst.startS) * bk), 0, pS), v: clamp(Math.round(burst.startV + (pV - burst.startV) * bk), 0, pV), e: 0 };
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
      if (bridge && typeof bridge.match3Output === 'function') {
        try { bridge.match3Output(o.s, o.v, o.e); } catch (e) { /* ignore */ }
      }
      lastSent = { s: o.s, v: o.v, e: o.e };
      lastSentReal = now;
    }
  }

  function forceZeroAndStop(now) {
    out = { s: 0, v: 0, e: 0 }; lastSent = { s: 0, v: 0, e: 0 };
    if (bridge) {
      try { bridge.match3Output(0, 0, 0); } catch (e) { /* ignore */ }
      try { if (typeof bridge.match3Stop === 'function') bridge.match3Stop(); } catch (e) { /* ignore */ }
    }
    lastSentReal = now;
  }

  // ------------------------------------------------------------------ 主循环
  function updateFrame(dt) {
    var now = nowMs();
    pruneAnim(now);
    if (state === 'waiting') {
      advanceWaves(now);
      advanceVib(now);
      if (transient && now - transient.startReal >= transient.durMs) transient = null;
      if (cfg.caramelMode && state === 'waiting') {
        caramelRemainingMs -= dt;
        if (caramelRemainingMs <= 0) handleCaramelTimeout(now);
      }
    } else if (state === 'settling') {
      advanceWaves(now);
      advanceVib(now);
      if (transient && now - transient.startReal >= transient.durMs) transient = null;
      if (!hasReleaseActivity() && !hasVibActivity() && !animActive(now) && state === 'settling') {
        state = 'waiting';
        if (cfg.caramelMode) caramelRemainingMs = 10000;
      }
    } else if (state === 'resuming') {
      if (now - resumeStartReal >= 3000) state = 'waiting';
    } else if (state === 'sealing') {
      if (now - seal.startReal >= seal.totalMs) finishSeal(now);
    } else if (state === 'bursting') {
      if (now - burst.startReal >= burst.rampMs + burst.Tms) endBurst(now);
    } else if (state === 'cooldown') {
      if (now - cooldownStartReal >= COOLDOWN_MS) state = 'result';
    }

    if (state === 'waiting' || state === 'settling' || state === 'paused' || state === 'resuming' || state === 'sealing' || state === 'bursting') {
      sendOutput(now, false);
    } else {
      out = { s: 0, v: 0, e: 0 };
    }
    updateUi(now);
    draw(now);
  }

  function frame() {
    var now = nowMs();
    var dt = Math.min(250, Math.max(0, now - lastFrameReal));
    lastFrameReal = now;
    updateFrame(dt);
    if (!manualMode) requestAnimationFrame(frame);
  }

  // ------------------------------------------------------------------ UI
  function fmtTime(ms) {
    var sec = Math.floor(ms / 1000);
    var m = Math.floor(sec / 60), s = sec % 60;
    return (m < 10 ? '0' : '') + m + ':' + (s < 10 ? '0' : '') + s;
  }
  function secText(x) { return Number(x).toFixed(1); }
  function ceilSec(ms) { return Math.max(0, Math.ceil(ms / 1000)); }

  function updateUi(now) {
    var shown = displayHG(now);
    var sh = shown.h, sg = shown.g;
    hBadgeEl.textContent = String(Math.min(sh, 100));
    hValEl.textContent = sh > 100 ? (sh + '（溢出）') : String(sh);
    gValEl.textContent = String(sg);
    totalValEl.textContent = String(sg + sh);
    outValEl.textContent = out.s + ' / ' + out.v + ' / ' + out.e;
    potFillEl.style.width = clamp(sh, 0, 100) + '%';

    var hint = readyHint;
    var showOverlay = true, title = '', sub = '', count = '';
    var startLabel = '开始游戏', startEnabled = false;
    var sealEnabled = false, pauseEnabled = false, pauseLabel = '暂停';
    var emergencyEnabled = isRoundActive();

    if (state === 'idle') {
      title = '准备好了吗？';
      sub = '每消除一颗糖，就向糖罐存入 1 点糖度 H；H 超过 100 就是溢罐爆表。\n规则书 v1 · 8×8 五色三消 · 红果金果不在这里，只有糖、回甘与特殊糖。';
      if (!bridge) sub += '\n本地预览模式（无蓝牙输出）';
      else if (!nativeReady) sub += '\n' + (hint || '等待蓝牙连接就绪…');
      startEnabled = nativeReady;
      if (bridge && !nativeReady) startLabel = '等待就绪…';
    } else if (state === 'waiting') {
      showOverlay = false;
      startLabel = '进行中…';
      sealEnabled = true; pauseEnabled = true;
    } else if (state === 'settling') {
      showOverlay = false;
      startLabel = '结算中…';
    } else if (state === 'paused') {
      title = '已暂停';
      sub = '仅待机状态可暂停：输出在 1.5 秒内渐降到 0；焦糖倒计时与一切计时冻结。\n按 P / Esc 或点「继续」恢复：先 3 秒倒计时，吮吸淡入当前底噪后继续。';
      pauseLabel = '继续'; pauseEnabled = true;
    } else if (state === 'resuming') {
      var rleft = Math.max(0, 3000 - (now - resumeStartReal));
      title = '恢复倒计时';
      sub = '吮吸淡入回当前底噪；倒计时结束后焦糖计时继续。';
      count = ceilSec(rleft) + ' 秒';
      pauseLabel = '恢复中…';
    } else if (state === 'sealing') {
      var elapsed = now - seal.startReal;
      if (elapsed < seal.durMs) {
        title = '封罐结算';
        sub = '封罐时糖度 H=' + seal.H_at + ' · 累计回甘 G=' + seal.G_at + '\n封罐浪 ' + secText(seal.durMs / 1000) + ' 秒 · 峰值 ' + seal.peakPct + '%×D吸\n缓升 → 峰值平台 → 缓落';
        count = ceilSec(seal.durMs - elapsed) + ' 秒';
      } else {
        title = '封罐余韵';
        sub = '吮吸在约 15%×D吸 的呼吸起伏上 4 秒内渐隐到零；震动 / 微电流为 0。';
        count = ceilSec(seal.totalMs - elapsed) + ' 秒';
      }
    } else if (state === 'bursting') {
      var be = now - burst.startReal;
      title = '溢罐爆表！';
      if (be < burst.rampMs) {
        sub = '糖度超过 100 · 落雷：0.25 秒内吮吸/震动升至惩罚上限…\n爆表时长 ' + burst.tSec + ' 秒';
        count = '落雷';
      } else {
        var highLeft = burst.Tms - (be - burst.rampMs);
        sub = '累计回甘 G=' + result.G + ' → 爆表 ' + burst.tSec + ' 秒\n吮吸 P吸 恒定；震动 2Hz 重击节拍；微电流' + (burst.electricEnabled && burst.cElectric > 0 ? '同步窗口 ' + burst.cElectric : '关闭');
        count = '剩余 ' + ceilSec(highLeft) + ' 秒';
      }
    } else if (state === 'cooldown') {
      var cdLeft = Math.max(0, COOLDOWN_MS - (now - cooldownStartReal));
      title = '强制冷却';
      sub = '本可封罐：' + secText(result.couldSealSec) + ' 秒 → 实际兑现：0；累计回甘值：' + result.G + '；爆表：' + result.burstSec + ' 秒；冷却：60 秒\n三通道为 0，可在手机页面调整下一局参数；冷却结束后需手动确认重开。';
      count = '冷却剩余 ' + ceilSec(cdLeft) + ' 秒';
      startLabel = '冷却中…';
    } else if (state === 'result') {
      if (result && result.type === 'seal') {
        title = '封罐结算';
        sub = '封罐时 H：' + result.H + ' · 累计回甘 G：' + result.G + ' · 合计成绩 G+H：' + result.total + '\n封罐浪时长：' + secText(result.waveSec) + ' 秒\n奖励结束，无冷却，可直接点击「开始游戏」重开。';
      } else if (result && result.type === 'burst') {
        title = '冷却结束';
        sub = '溢罐 · 累计回甘 G：' + result.G + ' · 本可封罐 ' + secText(result.couldSealSec) + ' 秒 → 实际兑现：0 · 爆表 ' + result.burstSec + ' 秒\n冷却：60 秒（已完成）\n可先调整上限，再点击「开始游戏」重新开始；新一局 H=0、G=0。';
      }
      startLabel = '开始游戏'; startEnabled = nativeReady;
      if (bridge && !nativeReady) { startLabel = '等待就绪…'; }
    } else if (state === 'aborted') {
      title = '已中止';
      sub = '原因：' + (result && result.reason ? result.reason : '中止') + '\n三通道已立即归零；本局作废、不计成绩、不进入奖励或惩罚、无冷却。';
      startLabel = '开始游戏'; startEnabled = nativeReady;
      if (bridge && !nativeReady) startLabel = '等待就绪…';
    }

    if (state !== 'waiting' && state !== 'settling') showOverlay = true;
    overlayEl.classList.toggle('hidden', !showOverlay);
    if (showOverlay) {
      if (ovTitleEl.textContent !== title) ovTitleEl.textContent = title;
      if (ovSubEl.textContent !== sub) ovSubEl.textContent = sub;
      if (ovCountdownEl.textContent !== count) ovCountdownEl.textContent = count;
    }
    if (btnStart.textContent !== startLabel) btnStart.textContent = startLabel;
    btnStart.disabled = !startEnabled;
    btnSeal.disabled = !sealEnabled;
    btnPause.disabled = !pauseEnabled;
    if (btnPause.dataset.label !== pauseLabel) {
      btnPause.dataset.label = pauseLabel;
      btnPause.textContent = '';
      btnPause.appendChild(document.createTextNode(pauseLabel));
      var sm = document.createElement('small'); sm.textContent = 'P / Esc · 仅待机'; btnPause.appendChild(sm);
    }
    btnEmergency.disabled = !emergencyEnabled;

    var stat = '';
    if (state === 'waiting') {
      stat = '待机 · 点选/拖动交换相邻两格' + (cfg.caramelMode ? ' · 焦糖限时 ' + secText(Math.max(0, caramelRemainingMs) / 1000) + ' 秒' : ' · 慢品无落子计时');
    } else if (state === 'settling') stat = '结算中 · 消除/掉落/连锁/释放浪播放中（不可封罐/暂停）';
    else if (state === 'paused') stat = '已暂停 · 焦糖计时冻结';
    else if (state === 'resuming') stat = '恢复倒计时';
    else if (state === 'sealing') stat = '封罐结算中（紧急停止仍有效）';
    else if (state === 'bursting') stat = '溢罐爆表进行中 · 随后强制冷却 60 秒';
    else if (state === 'cooldown') stat = '强制冷却 · 三通道为 0 · 可调整下一局上限';
    else if (state === 'result' && result && result.type === 'burst') stat = '冷却结束 · 累计回甘 ' + result.G + ' · 爆表 ' + result.burstSec + ' 秒';
    else if (state === 'result' && result && result.type === 'seal') stat = '封罐 · H=' + result.H + ' · G=' + result.G + ' · 合计 ' + result.total;
    else if (state === 'aborted') stat = '已中止 · 不计成绩';
    else stat = hint || (nativeReady ? '连接就绪 · 等待开始' : '等待蓝牙连接就绪…');
    if (statusTextEl.textContent !== stat) statusTextEl.textContent = stat;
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
  function tileAccent(c) {
    if (isNormal(c)) return COLORS_HEX[c.color];
    if (!c) return '#ffffff';
    return c.special === 'rainbow' ? '#ffd166' : (c.special === 'bomb' ? '#ff7fa8' : '#4fe3a5');
  }

  function drawTile(c, cx, cy, cell, opt) {
    opt = opt || {};
    var alpha = opt.alpha === undefined ? 1 : opt.alpha;
    var scale = opt.scale === undefined ? 1 : opt.scale;
    if (!c || alpha <= 0.001 || scale <= 0.01) return;
    var sz = cell * 0.8;
    var glow = opt.glow ? 1.8 : 1;
    ctx.save();
    ctx.globalAlpha = clamp(alpha, 0, 1);
    ctx.translate(cx, cy);
    if (opt.rot) ctx.rotate(opt.rot);
    ctx.scale(scale, scale);
    if (isNormal(c)) {
      ctx.save();
      ctx.shadowColor = COLORS_HEX[c.color];
      ctx.shadowBlur = cell * 0.115 * glow;
      ctx.fillStyle = COLORS_HEX[c.color];
      roundRect(ctx, -sz / 2, -sz / 2, sz, sz, cell * 0.26); ctx.fill();
      ctx.restore();
      ctx.fillStyle = 'rgba(255,255,255,0.30)';
      ctx.beginPath(); ctx.arc(-sz * 0.20, -sz * 0.22, sz * 0.12, 0, Math.PI * 2); ctx.fill();
      ctx.fillStyle = 'rgba(255,255,255,0.10)';
      ctx.beginPath(); ctx.ellipse(0, sz * 0.25, sz * 0.27, sz * 0.09, 0, 0, Math.PI * 2); ctx.fill();
    } else {
      var sp = c.special;
      ctx.save();
      if (opt.glow) { ctx.shadowColor = tileAccent(c); ctx.shadowBlur = cell * 0.24; }
      ctx.fillStyle = sp === 'rainbow' ? '#2b2040' : '#171022';
      ctx.strokeStyle = tileAccent(c);
      ctx.lineWidth = Math.max(2, cell * 0.0375);
      roundRect(ctx, -sz / 2, -sz / 2, sz, sz, cell * 0.22); ctx.fill(); ctx.stroke();
      ctx.restore();
      ctx.fillStyle = '#ffffff';
      ctx.font = 'bold ' + Math.round(cell * (sp === 'rainbow' ? 0.48 : 0.42)) + 'px sans-serif';
      ctx.textAlign = 'center'; ctx.textBaseline = 'middle';
      var glyph = sp === 'lineH' ? '↔' : sp === 'lineV' ? '↕' : sp === 'bomb' ? '✹' : '✦';
      ctx.fillText(glyph, 0, 1);
    }
    if (opt.flash && opt.flash > 0) {
      ctx.globalAlpha = clamp(opt.flash * alpha, 0, 1);
      ctx.fillStyle = '#ffffff';
      roundRect(ctx, -sz / 2, -sz / 2, sz, sz, cell * 0.24); ctx.fill();
    }
    ctx.restore();
  }

  function drawBackground(W, Hh, cell) {
    ctx.clearRect(0, 0, W, Hh);
    ctx.fillStyle = '#0e0a17'; ctx.fillRect(0, 0, W, Hh);
    for (var gy = 0; gy < ROWS; gy++) for (var gx = 0; gx < COLS; gx++) {
      ctx.fillStyle = ((gx + gy) % 2 === 0) ? 'rgba(255,255,255,0.018)' : 'rgba(255,255,255,0.006)';
      ctx.fillRect(gx * cell, gy * cell, cell, cell);
    }
    ctx.strokeStyle = 'rgba(255,255,255,0.045)'; ctx.lineWidth = 1;
    for (var i = 0; i <= COLS; i++) {
      ctx.beginPath(); ctx.moveTo(i * cell + 0.5, 0); ctx.lineTo(i * cell + 0.5, Hh); ctx.stroke();
      ctx.beginPath(); ctx.moveTo(0, i * cell + 0.5); ctx.lineTo(W, i * cell + 0.5); ctx.stroke();
    }
  }

  function drawStaticBoard() {
    var cell = canvas.width / COLS;
    for (var y = 0; y < ROWS; y++) for (var x = 0; x < COLS; x++) {
      var c = board[y][x]; if (!c) continue;
      if (selected && selected.x === x && selected.y === y) {
        ctx.strokeStyle = '#ffffff'; ctx.lineWidth = Math.max(2, cell * 0.0375);
        roundRect(ctx, x * cell + 3, y * cell + 3, cell - 6, cell - 6, cell * 0.22); ctx.stroke();
      }
      drawTile(c, (x + 0.5) * cell, (y + 0.5) * cell, cell);
    }
  }

  function drawSlideTransition(tr, p) {
    var cell = canvas.width / COLS;
    var fromPos = gridPositions(tr.from);
    var toPos = gridPositions(tr.to);
    var t = smooth(p);
    var lift = Math.sin(Math.PI * t);
    fromPos.forEach(function (fp, tile) {
      var tp = toPos.get(tile) || fp;
      var cx = (fp.x + (tp.x - fp.x) * t + 0.5) * cell;
      var cy = (fp.y + (tp.y - fp.y) * t + 0.5) * cell;
      drawTile(tile, cx, cy, cell, { scale: 1 + 0.06 * lift, glow: lift > 0.08 });
    });
  }

  function drawDropTransition(tr, p) {
    var cell = canvas.width / COLS;
    var fromPos = gridPositions(tr.from);
    var bornIndex = new Map();
    for (var bx = 0; bx < COLS; bx++) {
      var bornCount = 0;
      for (var by = 0; by < ROWS; by++) {
        var bc = tr.to[by] && tr.to[by][bx];
        if (bc && !fromPos.has(bc)) { bornIndex.set(bc, bornCount); bornCount++; }
      }
    }
    for (var y = 0; y < ROWS; y++) for (var x = 0; x < COLS; x++) {
      var c = tr.to[y] && tr.to[y][x];
      if (!c) continue;
      var fp = fromPos.get(c);
      var startX = fp ? fp.x : x;
      var startY = fp ? fp.y : (-1 - (bornIndex.get(c) || 0) * 0.9);
      var dy = Math.abs(startY - y);
      var delay = Math.min(fp ? 0.18 : 0.24, dy * 0.012);
      var lp = clamp((p - delay) / (1 - delay), 0, 1);
      var e = easeOutCubic(lp);
      var nx = startX + (x - startX) * e;
      var ny = startY + (y - startY) * e;
      var cx = (nx + 0.5) * cell, cy = (ny + 0.5) * cell;
      if (lp < 0.98 && dy > 0.15) {
        ctx.save();
        ctx.globalAlpha = 0.12 * (1 - lp);
        ctx.strokeStyle = tileAccent(c);
        ctx.lineWidth = cell * 0.34;
        ctx.lineCap = 'round';
        ctx.beginPath(); ctx.moveTo(cx, cy - cell * 0.25 * (1 - lp)); ctx.lineTo(cx, cy - cell * 0.9 * (1 - lp)); ctx.stroke();
        ctx.restore();
      }
      var landing = lp > 0.82 ? (lp - 0.82) / 0.18 : 0;
      var settle = landing > 0 ? 1 + 0.035 * Math.sin(Math.PI * landing) : 1;
      drawTile(c, cx, cy, cell, { scale: settle, glow: lp < 1 && dy > 0.05 });
    }
  }

  function drawPopBurst(c, cx, cy, t, cell, x, y) {
    var out = easeOutCubic(t);
    var accent = tileAccent(c);
    ctx.save();
    ctx.globalCompositeOperation = 'lighter';
    var glow = ctx.createRadialGradient(cx, cy, 0, cx, cy, cell * 0.82);
    glow.addColorStop(0, 'rgba(255,255,255,' + (0.42 * (1 - t)).toFixed(3) + ')');
    glow.addColorStop(0.45, 'rgba(255,220,160,' + (0.16 * (1 - t)).toFixed(3) + ')');
    glow.addColorStop(1, 'rgba(255,255,255,0)');
    ctx.fillStyle = glow;
    ctx.beginPath(); ctx.arc(cx, cy, cell * 0.82, 0, Math.PI * 2); ctx.fill();
    ctx.strokeStyle = '#ffffff';
    ctx.globalAlpha = 0.58 * (1 - t);
    ctx.lineWidth = Math.max(1, cell * 0.04 * (1 - t));
    ctx.beginPath(); ctx.arc(cx, cy, cell * (0.20 + 0.48 * out), 0, Math.PI * 2); ctx.stroke();
    ctx.restore();

    for (var i = 0; i < 7; i++) {
      var ang = (i * 2 * Math.PI / 7) + hash01(x, y, i + 11) * 0.75;
      var spd = 0.45 + hash01(x + 3, y, i + 21) * 0.55;
      var dist = cell * (0.14 + 0.52 * out * spd);
      var tx = cx + Math.cos(ang) * dist, ty = cy + Math.sin(ang) * dist;
      var sz = cell * (0.075 + hash01(x, y + 5, i) * 0.04) * (1 - t * 0.72);
      ctx.save();
      ctx.globalAlpha = clamp(1 - t * 1.08, 0, 1);
      ctx.fillStyle = i % 3 === 0 ? '#ffffff' : accent;
      ctx.translate(tx, ty); ctx.rotate(ang + out * 1.4);
      roundRect(ctx, -sz / 2, -sz / 2, sz, sz, sz * 0.3); ctx.fill();
      ctx.restore();
    }
    if (t < 0.42) {
      var star = 1 - t / 0.42;
      ctx.save();
      ctx.globalCompositeOperation = 'lighter';
      ctx.globalAlpha = 0.8 * star;
      ctx.strokeStyle = '#ffffff'; ctx.lineCap = 'round';
      ctx.lineWidth = cell * 0.035;
      for (var k = 0; k < 4; k++) {
        var a = k * Math.PI / 4;
        var len = cell * (0.22 + 0.28 * out);
        ctx.beginPath();
        ctx.moveTo(cx - Math.cos(a) * len, cy - Math.sin(a) * len);
        ctx.lineTo(cx + Math.cos(a) * len, cy + Math.sin(a) * len);
        ctx.stroke();
      }
      ctx.restore();
    }
  }

  function drawScoreLabel(tr, p) {
    var text = tr.meta && tr.meta.scoreText;
    if (!text) return;
    var W = canvas.width, Hh = canvas.height, cell = W / COLS;
    var o = tr.meta.origin || { x: 3.5, y: 3.5 };
    var cx = clamp((o.x + 0.5) * cell, cell * 2.0, W - cell * 2.0);
    var cy = clamp((o.y + 0.5) * cell, cell * 1.0, Hh - cell * 1.4) - cell * (0.25 + 0.55 * easeOutCubic(p));
    var alpha = p < 0.12 ? p / 0.12 : 1 - clamp((p - 0.58) / 0.42, 0, 1);
    if (alpha <= 0.01) return;
    ctx.save();
    ctx.globalAlpha = alpha;
    ctx.font = '800 ' + Math.round(cell * 0.27) + 'px -apple-system, "Segoe UI", "Microsoft YaHei", sans-serif';
    ctx.textAlign = 'center'; ctx.textBaseline = 'middle';
    ctx.lineJoin = 'round';
    ctx.lineWidth = Math.max(3, cell * 0.075);
    ctx.strokeStyle = 'rgba(11,8,18,0.86)';
    ctx.strokeText(text, cx, cy);
    ctx.fillStyle = '#fff1c2';
    ctx.fillText(text, cx, cy);
    ctx.restore();
  }

  function drawPopTransition(tr, p) {
    var cell = canvas.width / COLS;
    var fromPos = gridPositions(tr.from);
    var toPos = gridPositions(tr.to);
    var origin = tr.meta && tr.meta.origin;
    var isWave = tr.meta && tr.meta.wave;
    var maxDelay = isWave ? 0.28 : 0.20;

    // 1) 未消除的糖保持原位（特殊糖生成位置在这阶段由「新糖」接管）
    for (var y = 0; y < ROWS; y++) for (var x = 0; x < COLS; x++) {
      var c = tr.to[y] && tr.to[y][x];
      if (!c || !fromPos.has(c)) continue;
      drawTile(c, (x + 0.5) * cell, (y + 0.5) * cell, cell);
    }

    // 2) 被消除的糖：先微微鼓胀闪白，再旋转缩没，并抛出同色糖屑与光环
    for (var fy = 0; fy < ROWS; fy++) for (var fx = 0; fx < COLS; fx++) {
      var fc = tr.from[fy] && tr.from[fy][fx];
      if (!fc || toPos.has(fc)) continue;
      var dist = origin ? Math.sqrt((fx - origin.x) * (fx - origin.x) + (fy - origin.y) * (fy - origin.y)) : 0;
      var delay = Math.min(maxDelay, dist * (isWave ? 0.03 : 0.022));
      var lp = clamp((p - delay) / (1 - delay), 0, 1);
      var cx = (fx + 0.5) * cell, cy = (fy + 0.5) * cell;
      if (lp <= 0) { drawTile(fc, cx, cy, cell); continue; }
      if (lp >= 1) continue;
      var young = clamp(lp / 0.22, 0, 1);
      var burst = clamp((lp - 0.22) / 0.78, 0, 1);
      var scale = lp < 0.22 ? 1 + 0.26 * smooth(young) : 1.26 * Math.pow(1 - burst, 1.35);
      var alpha = 1 - burst * burst;
      var drift = cell * 0.10 * burst;
      var ang = (hash01(fx, fy, 2) - 0.5) * 2 * Math.PI;
      var rot = (hash01(fx + 1, fy + 3, 7) - 0.5) * 1.5 * burst;
      drawTile(fc, cx + Math.cos(ang) * drift, cy + Math.sin(ang) * drift - cell * 0.05 * burst, cell, {
        scale: scale, alpha: alpha, rot: rot, flash: lp < 0.22 ? 0.44 * smooth(lp / 0.22) : 0.34 * (1 - burst)
      });
      drawPopBurst(fc, cx, cy, lp, cell, fx, fy);
    }

    // 3) 新生成的特殊糖：被消除的糖壳收拢后，带光晕弹入
    for (var ny = 0; ny < ROWS; ny++) for (var nx = 0; nx < COLS; nx++) {
      var nc = tr.to[ny] && tr.to[ny][nx];
      if (!nc || fromPos.has(nc)) continue;
      var appear = clamp((p - 0.40) / 0.60, 0, 1);
      if (appear <= 0) continue;
      var ncxp = (nx + 0.5) * cell, ncyp = (ny + 0.5) * cell;
      var ns = easeOutBack(appear);
      ctx.save();
      ctx.globalAlpha = 0.60 * (1 - appear * 0.55);
      ctx.strokeStyle = tileAccent(nc); ctx.lineWidth = Math.max(2, cell * 0.055);
      ctx.beginPath(); ctx.arc(ncxp, ncyp, cell * (0.28 + 0.30 * (1 - appear)), 0, Math.PI * 2); ctx.stroke();
      ctx.restore();
      drawTile(nc, ncxp, ncyp, cell, { scale: ns, glow: true });
    }
    drawScoreLabel(tr, p);
  }

  function drawBlastBeam(tr, p) {
    var meta = tr.meta || {};
    var W = canvas.width, Hh = canvas.height, cell = W / COLS;
    var ox = ((meta.origin ? meta.origin.x : 3.5) + 0.5) * cell;
    var oy = ((meta.origin ? meta.origin.y : 3.5) + 0.5) * cell;
    var rise = easeOutCubic(clamp(p / 0.52, 0, 1));
    var fade = 1 - clamp((p - 0.32) / 0.68, 0, 1);
    var type = meta.type;
    ctx.save();
    ctx.globalCompositeOperation = 'lighter';
    if (type === 'lineH' || type === 'lineV') {
      var isH = type === 'lineH';
      var accent = isH ? '#4fe3a5' : '#7fd8ff';
      var a1 = ctx.createLinearGradient(0, oy - cell, 0, oy + cell);
      a1.addColorStop(0, 'rgba(79,227,165,0)');
      a1.addColorStop(0.5, 'rgba(160,255,220,' + (0.68 * fade).toFixed(3) + ')');
      a1.addColorStop(1, 'rgba(79,227,165,0)');
      var a2 = ctx.createLinearGradient(ox - cell, 0, ox + cell, 0);
      a2.addColorStop(0, 'rgba(79,227,165,0)');
      a2.addColorStop(0.5, 'rgba(160,255,220,' + (0.68 * fade).toFixed(3) + ')');
      a2.addColorStop(1, 'rgba(79,227,165,0)');
      if (isH) {
        ctx.fillStyle = a1; ctx.fillRect(0, oy - cell, W * rise, cell * 2);
        ctx.fillStyle = 'rgba(255,255,255,' + (0.82 * fade).toFixed(3) + ')';
        ctx.fillRect(0, oy - cell * 0.12, W * rise, cell * 0.24);
        ctx.fillStyle = accent; ctx.beginPath(); ctx.arc(W * rise, oy, cell * 0.26 * fade, 0, Math.PI * 2); ctx.fill();
      } else {
        ctx.fillStyle = a2; ctx.fillRect(ox - cell, 0, cell * 2, Hh * rise);
        ctx.fillStyle = 'rgba(255,255,255,' + (0.82 * fade).toFixed(3) + ')';
        ctx.fillRect(ox - cell * 0.12, 0, cell * 0.24, Hh * rise);
        ctx.fillStyle = accent; ctx.beginPath(); ctx.arc(ox, Hh * rise, cell * 0.26 * fade, 0, Math.PI * 2); ctx.fill();
      }
    } else if (type === 'bomb') {
      ctx.globalAlpha = fade;
      for (var b = 0; b < 3; b++) {
        var rr = cell * (0.36 + (b * 0.42 + 0.24 + rise * 1.25) * 1.25);
        ctx.strokeStyle = b % 2 ? 'rgba(255,209,102,0.72)' : 'rgba(255,127,168,0.8)';
        ctx.lineWidth = Math.max(1.5, cell * (0.09 - b * 0.022) * (0.4 + fade));
        ctx.beginPath(); ctx.arc(ox, oy, rr, 0, Math.PI * 2); ctx.stroke();
      }
      var glow = ctx.createRadialGradient(ox, oy, 0, ox, oy, cell * 1.8 * (0.45 + rise));
      glow.addColorStop(0, 'rgba(255,244,214,' + (0.82 * fade).toFixed(3) + ')');
      glow.addColorStop(0.35, 'rgba(255,127,168,' + (0.35 * fade).toFixed(3) + ')');
      glow.addColorStop(1, 'rgba(255,127,168,0)');
      ctx.fillStyle = glow; ctx.beginPath(); ctx.arc(ox, oy, cell * 1.8, 0, Math.PI * 2); ctx.fill();
      ctx.strokeStyle = 'rgba(255,232,180,' + (0.72 * fade).toFixed(3) + ')';
      ctx.lineWidth = Math.max(2, cell * 0.045);
      for (var r = 0; r < 12; r++) {
        var ra = r * Math.PI / 6 + 0.13;
        var inner = cell * (0.34 + rise * 0.4);
        var outer = inner + cell * (0.45 + hash01(r, 2, 5) * 0.42) * fade;
        ctx.beginPath(); ctx.moveTo(ox + Math.cos(ra) * inner, oy + Math.sin(ra) * inner);
        ctx.lineTo(ox + Math.cos(ra) * outer, oy + Math.sin(ra) * outer); ctx.stroke();
      }
    } else if (type === 'rainbow') {
      ctx.globalAlpha = fade;
      for (var k = 0; k < 5; k++) {
        var rad = cell * (0.4 + k * 0.17 + rise * 1.65);
        ctx.strokeStyle = COLORS_HEX[k];
        ctx.lineWidth = Math.max(2, cell * 0.075);
        ctx.beginPath(); ctx.arc(ox, oy, rad, 0, Math.PI * 2); ctx.stroke();
      }
      var rg = ctx.createRadialGradient(ox, oy, 0, ox, oy, cell * 1.7 * (0.5 + rise));
      rg.addColorStop(0, 'rgba(255,255,255,' + (0.8 * fade).toFixed(3) + ')');
      rg.addColorStop(0.45, 'rgba(255,209,102,' + (0.28 * fade).toFixed(3) + ')');
      rg.addColorStop(1, 'rgba(255,255,255,0)');
      ctx.fillStyle = rg; ctx.beginPath(); ctx.arc(ox, oy, cell * 1.7, 0, Math.PI * 2); ctx.fill();
      ctx.strokeStyle = 'rgba(255,255,255,' + (0.66 * fade).toFixed(3) + ')';
      ctx.lineWidth = Math.max(2, cell * 0.04);
      for (var s = 0; s < 10; s++) {
        var sa = s * Math.PI / 5 + rise * 0.8;
        var r0 = cell * (0.38 + rise * 0.25), r1 = cell * (0.75 + rise * 1.25);
        ctx.beginPath(); ctx.moveTo(ox + Math.cos(sa) * r0, oy + Math.sin(sa) * r0);
        ctx.lineTo(ox + Math.cos(sa) * r1, oy + Math.sin(sa) * r1); ctx.stroke();
      }
    }
    ctx.restore();
  }

  function drawTransition(tr, p) {
    var W = canvas.width, Hh = canvas.height, cell = W / COLS;
    if (tr.kind === 'swap' || tr.kind === 'bounce') {
      drawSlideTransition(tr, p);
    } else if (tr.kind === 'drop') {
      drawDropTransition(tr, p);
    } else if (tr.kind === 'pop') {
      drawPopTransition(tr, p);
    } else if (tr.kind === 'blast') {
      var meta = tr.meta || {};
      var strength = meta.type === 'bomb' ? 0.055 : meta.type === 'rainbow' ? 0.04 : 0.018;
      var shake = Math.sin(p * Math.PI * 11) * cell * strength * (1 - p);
      ctx.save();
      ctx.translate(shake * 0.55, shake);
      drawPopTransition(tr, p);
      ctx.restore();
      drawBlastBeam(tr, p);
    }
  }

  function draw(now) {
    if (!ctx) return;
    var W = canvas.width, Hh = canvas.height, cell = W / COLS;
    drawBackground(W, Hh, cell);
    var active = activeTransition(now);
    if (active) drawTransition(active.tr, active.p);
    else drawStaticBoard();
  }

  // ------------------------------------------------------------------ 输入
  function cellFromEvent(e) {
    var r = canvas.getBoundingClientRect();
    if (!r.width || !r.height) return null;
    var x = Math.floor((e.clientX - r.left) / r.width * COLS);
    var y = Math.floor((e.clientY - r.top) / r.height * ROWS);
    if (x < 0 || x >= COLS || y < 0 || y >= ROWS) return null;
    return { x: x, y: y };
  }
  function tapCell(c, now) {
    if (state !== 'waiting' || !c) return;
    if (!selected) { selected = c; updateUi(now); draw(now); return; }
    if (selected.x === c.x && selected.y === c.y) { selected = null; updateUi(now); draw(now); return; }
    if (adjacent(selected, c)) {
      var s = selected; selected = null;
      attemptSwap(s, c, now);
    } else {
      selected = c;
    }
    updateUi(now); draw(now);
  }

  var dragStart = null;
  canvas.addEventListener('pointerdown', function (e) {
    if (e.button !== undefined && e.button !== 0) return;
    var c = cellFromEvent(e);
    dragStart = c ? { cell: c, x: e.clientX, y: e.clientY, moved: false } : null;
    if (e.pointerId !== undefined && canvas.setPointerCapture) { try { canvas.setPointerCapture(e.pointerId); } catch (err) { /* ignore */ } }
    e.preventDefault();
  });
  canvas.addEventListener('pointermove', function (e) {
    if (!dragStart) return;
    if (Math.abs(e.clientX - dragStart.x) > 10 || Math.abs(e.clientY - dragStart.y) > 10) dragStart.moved = true;
  });
  canvas.addEventListener('pointerup', function (e) {
    if (!dragStart) return;
    var start = dragStart.cell;
    var end = cellFromEvent(e);
    var moved = dragStart.moved;
    dragStart = null;
    if (state !== 'waiting') return;
    var now = nowMs();
    if (moved && end && (end.x !== start.x || end.y !== start.y)) {
      if (!adjacent(start, end)) {
        var dx = end.x - start.x, dy = end.y - start.y;
        if (Math.abs(dx) > Math.abs(dy)) end = { x: start.x + (dx > 0 ? 1 : -1), y: start.y }; else end = { x: start.x, y: start.y + (dy > 0 ? 1 : -1) };
      }
      if (end.x >= 0 && end.x < COLS && end.y >= 0 && end.y < ROWS && adjacent(start, end)) {
        selected = null;
        attemptSwap(start, end, now);
      }
      updateUi(now); draw(now);
    } else {
      tapCell(start, now);
    }
  });
  canvas.addEventListener('pointercancel', function () { dragStart = null; });
  canvas.addEventListener('contextmenu', function (e) { e.preventDefault(); });

  function handleKey(e) {
    var k = e.key;
    if (k === ' ' || k === 'Spacebar' || k === 'Space') { e.preventDefault(); sealAction(nowMs()); }
    else if (k === 'p' || k === 'P' || k === 'Escape') { e.preventDefault(); pauseAction(nowMs()); }
    else if (k === 'x' || k === 'X') { e.preventDefault(); emergencyAction(); }
  }
  document.addEventListener('keydown', handleKey);
  btnSeal.addEventListener('click', function () { sealAction(nowMs()); });
  btnPause.addEventListener('click', function () { pauseAction(nowMs()); });
  btnEmergency.addEventListener('click', emergencyAction);
  btnStart.addEventListener('click', function () {
    var now = nowMs();
    if (!(state === 'idle' || state === 'result' || state === 'aborted')) return;
    if (bridge) {
      if (!nativeReady) { readyHint = '尚未就绪，请先连接啵啵贝并停止声控采集'; updateUi(now); return; }
      var res = '消消乐启动失败';
      try { res = String(bridge.match3Start()); } catch (err) { res = '消消乐启动失败：' + err; }
      if (res !== 'OK') { readyHint = res || '暂时无法开始消消乐'; updateUi(now); return; }
      readConfigFromBridge();
    } else updateCfgSummary();
    lastFrameReal = now;
    startRound(now);
  });

  document.addEventListener('visibilitychange', function () {
    if (document.hidden && isRoundActive()) abortRound('页面隐藏', nowMs());
  });
  window.addEventListener('blur', function () {
    if (isRoundActive() && !manualMode) abortRound('失去焦点', nowMs());
  });

  // ------------------------------------------------------------------ 原生桥 API
  function snapshot(now) {
    var rows = [];
    for (var y = 0; y < ROWS; y++) {
      var row = [];
      for (var x = 0; x < COLS; x++) {
        var c = board[y][x];
        row.push(!c ? '.' : isNormal(c) ? String(c.color) : (c.special === 'lineH' ? 'H' : c.special === 'lineV' ? 'V' : c.special === 'bomb' ? 'B' : 'R'));
      }
      rows.push(row.join(''));
    }
    var trNow = activeTransition(now);
    return {
      state: state, H: H, G: G,
      board: rows,
      animation: trNow ? {
        active: animActive(now),
        kind: trNow.tr.kind,
        progress: trNow.p,
        elapsedMs: Math.round(trNow.elapsed),
        totalMs: anim ? anim.totalMs : 0,
        transitions: anim ? anim.transitions.map(function (t) { return t.kind; }) : []
      } : { active: false, kind: null, progress: 0, elapsedMs: 0, totalMs: anim ? anim.totalMs : 0, transitions: [] },
      out: { s: out.s, v: out.v, e: out.e },
      lastSent: { s: lastSent.s, v: lastSent.v, e: lastSent.e },
      caramelRemainingMs: caramelRemainingMs,
      waveKind: waveCurrent ? waveCurrent.kind : null,
      wavePending: wavePending.map(function (w) { return { kind: w.kind, durMs: w.durMs, peakPct: w.peakPct, specialType: w.specialType }; }),
      hasVib: hasVibActivity(),
      result: result,
      cfg: { dSuction: cfg.dSuction, pSuction: cfg.pSuction, dVibration: cfg.dVibration, pVibration: cfg.pVibration, cElectric: cfg.cElectric, electricEnabled: cfg.electricEnabled, inventoryBonus: cfg.inventoryBonus, caramelMode: cfg.caramelMode },
      nativeReady: nativeReady
    };
  }
  window.BoboMatch3 = {
    setReady: function (ready, message) {
      nativeReady = !!ready;
      if (typeof message === 'string' && message.length) readyHint = message;
      updateUi(nowMs());
    },
    setConfig: function (json) { try { cfg = normalizeCfg(typeof json === 'string' ? JSON.parse(json) : json); } catch (e) { /* ignore */ } updateCfgSummary(); updateUi(nowMs()); },
    forceStop: function (reason) {
      var now = nowMs();
      if (isRoundActive()) abortRound(reason || '原生已强制停止', now);
      else {
        state = 'idle'; result = null; paused = null; seal = null; burst = null; transient = null; waveCurrent = null; wavePending = []; releaseScheduled = false; vibCurrent = null; vibQueue = []; selected = null; clearAnim();
        out = { s: 0, v: 0, e: 0 }; lastSent = { s: 0, v: 0, e: 0 };
        updateUi(now); draw(now);
      }
    },
    getState: function () { return snapshot(nowMs()); }
  };

  if (manualMode) {
    window.BoboMatch3.__test = {
      advance: function (ms) { var rem = ms; while (rem > 0) { var d = Math.min(10, rem); testClock += d; rem -= d; updateFrame(d); } },
      snapshot: function () { return snapshot(nowMs()); },
      setConfig: function (c) { cfg = normalizeCfg(c); updateCfgSummary(); },
      setNoShuffle: function (v) { testNoShuffle = !!v; },
      setBoard: function (rows, h, g, cfgObj) {
        if (cfgObj) { cfg = normalizeCfg(cfgObj); updateCfgSummary(); }
        nextSpecialId = 1; board = [];
        for (var y = 0; y < ROWS; y++) {
          board[y] = [];
          for (var x = 0; x < COLS; x++) {
            var ch = rows[y][x];
            if (ch >= '0' && ch <= '4') board[y][x] = makeNormal(Number(ch));
            else if (ch === 'H') board[y][x] = makeSpecial('lineH');
            else if (ch === 'V') board[y][x] = makeSpecial('lineV');
            else if (ch === 'B') board[y][x] = makeSpecial('bomb');
            else if (ch === 'R') board[y][x] = makeSpecial('rainbow');
            else board[y][x] = null;
          }
        }
        H = h || 0; G = g || 0; selected = null; playerHandBatch = 0;
        waveCurrent = null; wavePending = []; releaseScheduled = false; vibCurrent = null; vibQueue = [];
        transient = null; baseTrans = null; paused = null; seal = null; burst = null; result = null;
        clearAnim();
        out = { s: 0, v: 0, e: 0 }; lastSent = { s: 0, v: 0, e: 0 }; lastSentReal = nowMs();
        state = 'waiting'; caramelRemainingMs = cfg.caramelMode ? 10000 : 0;
        updateUi(nowMs()); draw(nowMs());
      },
      start: function () { startRound(nowMs()); },
      swap: function (x1, y1, x2, y2) { return attemptSwap({ x: x1, y: y1 }, { x: x2, y: y2 }, nowMs()); },
      pressKey: function (keyName) { handleKey({ key: keyName, preventDefault: function () {} }); },
      seal: function () { sealAction(nowMs()); },
      pause: function () { pauseGame(nowMs()); },
      resume: function () { resumeGame(nowMs()); },
      emergency: function () { emergencyAction(); },
      timeoutCaramel: function () { handleCaramelTimeout(nowMs()); },
      hasMove: function () { return hasPossibleMove(); },
      hasRuns: function () { var r = findRuns(); return r.runsH.length > 0 || r.runsV.length > 0; },
      getBoard: function () { return board; }
    };
  }

  // 初始画布预览（H=0 冷启动牌面；点击开始会重新生成）
  board = [];
  generateBoardKeepSpecials();
  updateCfgSummary();
  updateUi(nowMs());
  draw(nowMs());
  if (!manualMode) { lastFrameReal = nowMs(); requestAnimationFrame(frame); }
})();
