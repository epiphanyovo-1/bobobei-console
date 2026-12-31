/*
 * 啵啵贝 · 跳一跳《蓄力》规则桥接（运行在上游单文件 iframe 内）
 * -----------------------------------------------------------------------------
 * 上游 index.html（tycofficial/tiaoyitiao，commit 16a52c13…）保持完整玩法、场景、
 * Three.js、模型、皮肤、粒子、音频与内嵌资源；本文件只做三件事：
 *   1. 把上游 3D 画面留作游戏舞台（隐藏会与规则书冲突的原版主页/暂停菜单/原版结算/无敌开关）；
 *   2. 把蓄力、松开、落地、失败等事件通过 postMessage 报告给父页面规则引擎；
 *   3. 响应父页面按钮/键盘指令（蓄力开始/松开/开始新局/冻结），并实现规则书的
 *      4.5 秒自动脱手（前 2.5s 满蓄 + 再按住 2.0s）。
 * 规则输出（吮吸/震动/微电流、标准/硬核、收手、爆表、余韵等）在父页面 jump.js。
 */
(function () {
  'use strict';
  var API = null;
  var parentWin = window.parent;
  var autoTimer = null;
  var autoReleasePending = false;

  function post(type, payload) {
    var data = payload || {};
    data.source = 'bobo-jump-upstream';
    data.type = type;
    try { parentWin.postMessage(data, '*'); } catch (e) { /* ignore */ }
  }

  // 原版 UI 隐藏：规则书要求无暂停、无原版结算/主页；画面仍完整展示上游 3D 舞台。
  try {
    var style = document.createElement('style');
    style.id = 'bobo-rule-style';
    style.textContent =
      '#hud,#home,#over,#menu,#rank,#about,#home-info,#skins,#share-button,#loading,#graphics-status,#relay-turn,#unsupported,#capsule{display:none!important}' +
      '#stage>canvas{touch-action:none}';
    (document.head || document.documentElement).appendChild(style);
  } catch (e) { /* ignore */ }

  function canonicalCode(e) {
    var c = e.code || '', k = e.key || '';
    if (c === 'Space' || k === ' ' || k === 'Spacebar' || k === 'Space') return 'Space';
    if (c === 'ArrowDown' || k === 'ArrowDown') return 'ArrowDown';
    if (c === 'KeyX' || k === 'x' || k === 'X') return 'KeyX';
    if (c === 'Escape' || k === 'Escape' || k === 'Esc') return 'Escape';
    if (c === 'KeyP' || k === 'p' || k === 'P') return 'KeyP';
    return '';
  }
  function onKey(e, action) {
    var code = canonicalCode(e);
    if (!code) return;
    e.preventDefault();
    e.stopImmediatePropagation();
    if (code === 'Escape' || code === 'KeyP') return; // P/Esc 不绑定，也不允许触发上游暂停菜单
    post('key', { action: action, code: code, key: e.key || '', repeat: !!e.repeat });
  }
  // 捕获阶段拦截，早于上游的冒泡键盘监听（上游空格/Esc 因此不会自行蓄力/暂停）
  window.addEventListener('keydown', function (e) { onKey(e, 'down'); }, true);
  window.addEventListener('keyup', function (e) { onKey(e, 'up'); }, true);

  function clearAuto() {
    if (autoTimer !== null) { clearTimeout(autoTimer); autoTimer = null; }
  }

  window.addEventListener('message', function (ev) {
    var d = ev.data;
    if (!d || d.source !== 'bobo-jump-rule' || !API) return;
    var ok;
    switch (d.type) {
      case 'startRound':
        clearAuto(); autoReleasePending = false;
        ok = API.startRound();
        if (!ok) post('rejected', { action: 'startRound' });
        break;
      case 'beginCharge':
        ok = API.beginCharge(d.pointer || 'ruleBtn', performance.now());
        if (!ok) post('rejected', { action: 'beginCharge' });
        break;
      case 'releaseCharge':
        ok = API.endCharge(d.pointer || 'ruleBtn', d.hold, performance.now());
        if (!ok) post('rejected', { action: 'releaseCharge' });
        break;
      case 'cancelCharge':
        API.cancelCharge();
        break;
      case 'freeze':
        clearAuto(); autoReleasePending = false;
        API.freeze();
        break;
      case 'probe':
        post('info', { info: API.getInfo() });
        break;
    }
  });

  window.__jumpBridgeIntake = function (api) {
    API = api;
    window.__jumpBridge = {
      onUpstreamReady: function () {
        post('ready', { info: API.getInfo() });
      },
      onRoundStart: function () {
        clearAuto(); autoReleasePending = false;
        if (API.hideScore) API.hideScore();
        post('roundStart', API.getLandInfo());
      },
      onChargeStart: function () {
        clearAuto();
        autoReleasePending = false;
        post('chargeStart', { at: performance.now() });
        // 规则书：满蓄（2.5s）后继续按住满 2.0s（共 4.5s）自动脱手，按 q=1 最大跳距判定。
        autoTimer = setTimeout(function () {
          autoTimer = null;
          try {
            var info = API.getInfo();
            if (info.mode !== 'play' || info.paused || info.bottleStatus !== 'prepare' || !info.activePointer) return;
            var ptr = API.getPointer();
            autoReleasePending = true;
            var ok = API.endCharge(ptr, 4.5, performance.now());
            if (!ok) autoReleasePending = false;
          } catch (e) { autoReleasePending = false; }
        }, 4500);
      },
      onChargeEnd: function (hold) {
        clearAuto();
        post('chargeEnd', { hold: Number(hold), auto: autoReleasePending });
        autoReleasePending = false;
      },
      onCancel: function () {
        clearAuto(); autoReleasePending = false;
        post('cancel', {});
      },
      onLand: function (hit) {
        // 排队到微任务：上游 land() 在钩子返回后才更新 jumps/combo；微任务中读取即为落定值。
        Promise.resolve().then(function () {
          if (API.hideScore) API.hideScore();
          var info = API.getLandInfo();
          post('land', {
            hit: Number(hit), jumps: info.jumps, combo: info.combo, order: info.order,
            nextOrder: info.nextOrder, score: info.score, mode: info.mode
          });
        });
      },
      // 供测试/诊断：在 iframe 内取上游只读快照
      probe: function () { return API.getInfo(); }
    };
  };
})();
