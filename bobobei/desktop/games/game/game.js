/*
 * 打地鼠 · 无尽模式（啵啵贝控制台小游戏）
 * Adapted from hudazaan/whack-a-mole (MIT, Copyright (c) 2023 Piyush K. Das)
 * Upstream: https://github.com/hudazaan/whack-a-mole
 * Rewritten: endless mode (one miss or "结束本局" ends the run and starts the
 * configurable punishment period), combo-scaled trigger levels and a native bridge
 * (AndroidGame.requestStart / getPenaltySeconds / onHit / onMiss / onForfeit / onPenaltyEnd).
 * Native bridge is optional: without window.AndroidGame the game runs in local preview mode.
 */
(function () {
  'use strict';

  var bridge = window.AndroidGame || null;
  var squares = Array.prototype.slice.call(document.querySelectorAll('.square'));
  var scoreEl = document.getElementById('score');
  var comboEl = document.getElementById('combo');
  var currentEl = document.getElementById('current-intensity');
  var stateLabel = document.getElementById('state-label');
  var startBtn = document.getElementById('start-button');
  var quitBtn = document.getElementById('quit-button');
  var messageEl = document.getElementById('message');
  var overlay = document.getElementById('overlay');
  var overlayTitle = document.getElementById('overlay-title');
  var overlaySub = document.getElementById('overlay-sub');
  var penaltyRemainingEl = document.getElementById('penalty-remaining');

  var running = false;
  var penaltyActive = false;
  var combo = 0;
  var score = 0;
  var activeIndex = -1;
  var lastIndex = -1;
  var spawnTimer = null;
  var hideTimer = null;
  var hitTimer = null;
  var penaltyTimer = null;
  var penaltyEndsAt = 0;
  var penaltyFinalScore = 0;
  var penaltyFinalCombo = 0;
  var penaltyByQuit = false;
  var nativeReady = !bridge;

  var FIRST_SPAWN_DELAY_MS = 420;
  var SPAWN_GAP_MS = 300;
  var DEFAULT_PENALTY_SECONDS = 30;

  function intensityPctForCombo(c) {
    return Math.min(100, Math.max(0, c) * 5);
  }

  function updateHud() {
    scoreEl.textContent = String(score);
    comboEl.textContent = String(combo);
    currentEl.textContent = penaltyActive ? '—' : intensityPctForCombo(combo) + '%';
  }

  function setMessage(text, kind) {
    messageEl.textContent = text || '';
    messageEl.className = 'message' + (kind ? ' ' + kind : '');
  }

  function clearTimer(name) {
    if (name === 'spawn' && spawnTimer !== null) {
      clearTimeout(spawnTimer);
      spawnTimer = null;
    } else if (name === 'hide' && hideTimer !== null) {
      clearTimeout(hideTimer);
      hideTimer = null;
    } else if (name === 'hit' && hitTimer !== null) {
      clearTimeout(hitTimer);
      hitTimer = null;
    }
  }

  function clearAllTimers() {
    clearTimer('spawn');
    clearTimer('hide');
    clearTimer('hit');
  }

  function clearPenaltyTimer() {
    if (penaltyTimer !== null) {
      clearInterval(penaltyTimer);
      penaltyTimer = null;
    }
  }

  function clearSquares() {
    squares.forEach(function (square) {
      square.classList.remove('mole');
      square.classList.remove('hit');
    });
  }

  function callBridge(method, arg) {
    if (!bridge || typeof bridge[method] !== 'function') return undefined;
    try {
      // Forward only the provided arguments; zero-argument native methods such as
      // onPenaltyEnd() must not receive a stray `undefined` parameter.
      return bridge[method].apply(bridge, Array.prototype.slice.call(arguments, 1));
    } catch (err) {
      if (window.console && console.error) console.error('bridge.' + method + ' failed', err);
      return undefined;
    }
  }

  function getPenaltySeconds() {
    if (bridge && typeof bridge.getPenaltySeconds === 'function') {
      try {
        var v = parseInt(String(bridge.getPenaltySeconds()), 10);
        if (!isNaN(v) && v > 0) return Math.min(120, Math.max(1, v));
      } catch (err) {
        if (window.console && console.error) console.error('getPenaltySeconds failed', err);
      }
    }
    return DEFAULT_PENALTY_SECONDS;
  }

  function spawnMole() {
    if (!running || penaltyActive) return;
    var idx;
    if (squares.length > 1) {
      do {
        idx = Math.floor(Math.random() * squares.length);
      } while (idx === lastIndex);
    } else {
      idx = 0;
    }
    lastIndex = idx;
    activeIndex = idx;
    var square = squares[idx];
    square.classList.remove('hit');
    square.classList.add('mole');

    // 地鼠停留时间：随连击略微缩短（约 1.02s -> 0.55s），最低 520ms。
    var aliveMs = Math.max(520, 1050 - combo * 25);
    hideTimer = setTimeout(function () {
      hideTimer = null;
      if (running && activeIndex === idx) {
        beginPenalty(false);
      }
    }, aliveMs);
  }

  function updatePenaltyRemaining() {
    if (!penaltyActive) return 0;
    var remainingMs = penaltyEndsAt - Date.now();
    var remainingSec = Math.max(0, Math.ceil(remainingMs / 1000));
    penaltyRemainingEl.textContent = '剩余惩罚时间：' + remainingSec + ' 秒';
    return remainingMs;
  }

  function tickPenalty() {
    if (!penaltyActive) return;
    var remainingMs = updatePenaltyRemaining();
    if (remainingMs <= 0) finishPenalty();
  }

  function beginPenalty(byQuit) {
    if (penaltyActive) return;
    var finalScore = score;
    var finalCombo = combo;

    clearAllTimers();
    clearPenaltyTimer();
    clearSquares();
    running = false;
    activeIndex = -1;
    lastIndex = -1;
    combo = 0;
    penaltyActive = true;
    penaltyByQuit = !!byQuit;
    penaltyFinalScore = finalScore;
    penaltyFinalCombo = finalCombo;
    var seconds = getPenaltySeconds();
    penaltyEndsAt = Date.now() + seconds * 1000;

    updateHud();
    startBtn.disabled = true;
    startBtn.textContent = '惩罚中…';
    quitBtn.disabled = true;
    stateLabel.textContent = '惩罚模式';
    overlay.classList.remove('hidden');
    overlayTitle.textContent = byQuit ? '已结束本局 · 本局失败' : '被地鼠逃掉了！';
    overlaySub.textContent = '本局得分 ' + finalScore + ' · 最高连击 ' + finalCombo + '\n惩罚模式已启动，期间不能重新开始';
    updatePenaltyRemaining();
    setMessage(byQuit ? '结束本局等同失败 → 惩罚模式启动' : '漏掉地鼠 → 惩罚模式：最高强度', 'bad');
    penaltyTimer = setInterval(tickPenalty, 200);

    if (bridge) {
      if (byQuit) callBridge('onForfeit', finalScore);
      else callBridge('onMiss', finalScore);
    }
  }

  function finishPenalty() {
    if (!penaltyActive) return;
    penaltyActive = false;
    clearPenaltyTimer();
    penaltyEndsAt = 0;
    combo = 0;
    running = false;
    activeIndex = -1;
    lastIndex = -1;
    updateHud();
    penaltyRemainingEl.textContent = '剩余惩罚时间：0 秒';
    overlay.classList.remove('hidden');
    overlayTitle.textContent = '惩罚结束';
    overlaySub.textContent = '上局得分 ' + penaltyFinalScore + ' · 最高连击 ' + penaltyFinalCombo + '\n可以重新开始了';
    startBtn.textContent = '重新开始';
    quitBtn.disabled = true;
    stateLabel.textContent = '等待开始';
    startBtn.disabled = bridge ? !nativeReady : false;
    setMessage('惩罚结束，点击「重新开始」再来一局', '');
    callBridge('onPenaltyEnd');
  }

  function hitMole(idx) {
    if (!running || penaltyActive || idx !== activeIndex) return;
    clearTimer('spawn');
    clearTimer('hide');
    activeIndex = -1;

    var square = squares[idx];
    square.classList.remove('mole');
    square.classList.add('hit');
    clearTimer('hit');
    hitTimer = setTimeout(function () {
      hitTimer = null;
      square.classList.remove('hit');
    }, 150);

    score += 1;
    combo += 1;
    updateHud();
    setMessage('命中 · ' + combo + ' 连击 → 持续强度 ' + intensityPctForCombo(combo) + '%', 'good');
    callBridge('onHit', combo);

    spawnTimer = setTimeout(function () {
      spawnTimer = null;
      spawnMole();
    }, SPAWN_GAP_MS);
  }

  function resetVisuals() {
    clearAllTimers();
    clearPenaltyTimer();
    clearSquares();
    overlay.classList.add('hidden');
    penaltyRemainingEl.textContent = '';
    quitBtn.disabled = true;
    stateLabel.textContent = '等待开始';
    startBtn.textContent = '开始游戏';
  }

  function startLocalGame() {
    clearAllTimers();
    clearPenaltyTimer();
    clearSquares();
    activeIndex = -1;
    lastIndex = -1;
    running = true;
    penaltyActive = false;
    penaltyEndsAt = 0;
    combo = 0;
    score = 0;
    updateHud();

    overlay.classList.add('hidden');
    penaltyRemainingEl.textContent = '';
    startBtn.disabled = true;
    startBtn.textContent = '进行中…';
    quitBtn.disabled = false;
    stateLabel.textContent = '进行中';
    setMessage('看清地鼠，快速点它！命中后强度持续输出并逐连击提升；漏掉一只或点「结束本局」都会失败并进入惩罚。', '');

    spawnTimer = setTimeout(function () {
      spawnTimer = null;
      spawnMole();
    }, FIRST_SPAWN_DELAY_MS);
  }

  function handleStartClick() {
    if (running || penaltyActive) return;
    if (bridge) {
      var result = '小游戏启动失败';
      try {
        result = String(bridge.requestStart());
      } catch (err) {
        result = '小游戏启动失败：' + err;
      }
      if (result !== 'OK') {
        setMessage(result || '暂时无法开始游戏', 'warn');
        return;
      }
    } else {
      nativeReady = true;
    }
    startLocalGame();
  }

  function forfeitCurrent() {
    if (!running || penaltyActive) return;
    // 选择「结束本局」等同失败：走与漏掉相同的惩罚流程，之后不能主动重新开始。
    beginPenalty(true);
  }

  squares.forEach(function (square, idx) {
    square.addEventListener('click', function () {
      // 通过 data-index 而非事件坐标，保证原生 WebView 点击映射可靠。
      var index = parseInt(square.getAttribute('data-index'), 10);
      hitMole(isNaN(index) ? idx : index);
    });
  });

  startBtn.addEventListener('click', handleStartClick);
  quitBtn.addEventListener('click', forfeitCurrent);

  // Native bridge API (called from MainActivity via evaluateJavascript).
  window.BoboMole = {
    setReady: function (ready, message) {
      nativeReady = !!ready;
      if (penaltyActive) {
        startBtn.disabled = true;
        quitBtn.disabled = true;
        return;
      }
      if (!running) {
        startBtn.disabled = bridge ? !nativeReady : false;
        if (typeof message === 'string' && message.length > 0) {
          setMessage(message, nativeReady ? 'good' : 'warn');
        }
      }
    },
    stopForLeave: function (reason) {
      clearAllTimers();
      clearPenaltyTimer();
      clearSquares();
      running = false;
      penaltyActive = false;
      penaltyEndsAt = 0;
      activeIndex = -1;
      lastIndex = -1;
      combo = 0;
      score = 0;
      updateHud();
      resetVisuals();
      nativeReady = !bridge;
      startBtn.disabled = !!bridge;
      setMessage(reason || '已离开小游戏，本局已结束', '');
    },
    forceStop: function (reason) {
      var wasActive = running || penaltyActive;
      clearAllTimers();
      clearPenaltyTimer();
      clearSquares();
      running = false;
      penaltyActive = false;
      penaltyEndsAt = 0;
      activeIndex = -1;
      lastIndex = -1;
      combo = 0;
      score = 0;
      updateHud();
      resetVisuals();
      nativeReady = false;
      startBtn.disabled = true;
      if (wasActive) {
        setMessage(reason || '小游戏已停止', 'bad');
      } else if (reason) {
        setMessage(reason, 'warn');
      }
    }
  };

  updateHud();
  if (bridge) {
    startBtn.disabled = true;
    setMessage('等待连接就绪…', '');
  } else {
    setMessage('本地预览模式：点击开始游戏', '');
  }
})();
