/* 桌面版 AndroidGame 桥：把 Android 的小游戏 JS 资源接到本地 Python 后端。
   每款游戏的强度/模式配置从后端 /api/desktop/game-config 读取，与 Android 端配置模型对齐：
   打地鼠：GameConfig；贪吃蛇/消消乐/扑翅/跳一跳：D吸/P吸/D震/P震/C电 + 模式/开关。
   配置由桌面外壳的「游戏设置」弹窗修改并持久化到本机。 */
(function () {
  'use strict';
  const token = new URLSearchParams(location.search).get('token') || '';

  function headers() {
    const h = { 'Content-Type': 'application/json' };
    if (token) h['X-Access-Token'] = token;
    return h;
  }

  function requestSync(method, path, body) {
    try {
      const xhr = new XMLHttpRequest();
      xhr.open(method, path, false);
      const h = headers();
      Object.keys(h).forEach(k => xhr.setRequestHeader(k, h[k]));
      xhr.send(body === undefined ? null : JSON.stringify(body));
      let data = {};
      try { data = JSON.parse(xhr.responseText || '{}'); } catch (e) { data = {}; }
      data._http = xhr.status;
      return data;
    } catch (e) {
      return { ok: false, message: '本地服务连接失败：' + (e && e.message ? e.message : e) };
    }
  }

  function sendAsync(path, body) {
    try { fetch(path, { method: 'POST', headers: headers(), body: JSON.stringify(body || {}) }).catch(() => {}); } catch (e) {}
  }

  function output(suction, vibration, electric) {
    sendAsync('/api/desktop/output', { suction: suction, vibration: vibration, electric: electric });
  }

  let current = '', hits = 0;
  function outcome() {
    if(current === 'mole')return '最高连击 '+hits;
    const app = {snake:window.BoboSnake, match3:window.BoboMatch3, flap:window.BoboFlap, jump:window.BoboJump}[current];
    const r = app && app.getState && app.getState().result;
    if(!r)return '本局结束';
    if(r.type==='abort')return '中止 · '+(r.reason || '离开游戏');
    const label = {molt:'蜕皮结算', cold:'受凉结束', burst:'爆表', close:'收手结算',
      seal:current==='match3'?'封罐结算':'安全落地'}[r.type] || '本局结束';
    const stats = {snake:'长度 '+(r.len||0)+' · 红 '+(r.red||0)+' / 金 '+(r.gold||0)+' / 冰 '+(r.ice||0),
      match3:'糖度 '+(r.preH ?? r.H ?? 0)+' · 回甘 '+(r.G||0),flap:'穿过 '+(r.N||0)+' 管',jump:'第 '+(r.N||0)+' 跳'};
    return label+' · '+stats[current];
  }
  function stopOutput() {
    let result='本局结束';
    try { result=outcome(); } catch(e) {}
    requestSync('POST', '/api/desktop/stop', { mode:current, result });
  }

  function startMode(mode, failText) {
    const r = requestSync('POST', '/api/desktop/start', { mode: mode });
    if (r && r.ok) { current=mode; hits=0; }
    return (r && r.ok) ? 'OK' : ((r && (r.message || r.error)) || failText || '启动失败');
  }

  const FALLBACK = {
    mole: { maxSuction: 40, maxVibration: 40, maxElectric: 0, penaltyPercent: 100, penaltySeconds: 30 },
    snake: { dSuction: 20, pSuction: 45, dVibration: 30, pVibration: 70, cElectric: 0, electricEnabled: false, penaltySeconds: 10 },
    match3: { dSuction: 20, pSuction: 45, dVibration: 30, pVibration: 70, cElectric: 0, electricEnabled: false, inventoryBonus: false, caramelMode: false },
    flap: { dSuction: 20, pSuction: 45, dVibration: 30, pVibration: 70, cElectric: 0, electricEnabled: false, mode: 'standard', burstSeconds: 10 },
    jump: { dSuction: 20, pSuction: 45, dVibration: 30, pVibration: 70, cElectric: 0, electricEnabled: false, mode: 'standard', baseT: 4, burstSeconds: 10, dwellWave: false, chargeTick: false }
  };

  function getConfig(game) {
    const r = requestSync('GET', '/api/desktop/game-config?game=' + encodeURIComponent(game));
    return (r && r.ok && r.config) ? r.config : Object.assign({}, FALLBACK[game]);
  }

  function round(x) { return Math.max(0, Math.min(100, Math.round(x))); }

  // ---------------------------------------------------------------- 打地鼠：命中持续输出 + 失败惩罚（按配置）
  let moleActive = false;
  let moleHeld = { suction: 0, vibration: 0, electric: 0 };
  let moleTicker = null;
  let molePenaltyTimer = null;

  function moleSendHeld() {
    if (!moleActive) return;
    sendAsync('/api/desktop/output', moleHeld);
  }

  function moleStopTicker() {
    if (moleTicker) { clearInterval(moleTicker); moleTicker = null; }
    if (molePenaltyTimer) { clearTimeout(molePenaltyTimer); molePenaltyTimer = null; }
  }

  function moleStartTicker() {
    moleStopTicker();
    moleTicker = setInterval(moleSendHeld, 1200);
  }

  window.AndroidGame = {
    requestStart: function () {
      const r = startMode('mole', '无法开始打地鼠');
      if (r === 'OK') {
        moleActive = true;
        moleHeld = { suction: 0, vibration: 0, electric: 0 };
        moleStartTicker();
        if (window.BoboMole && window.BoboMole.setReady) window.BoboMole.setReady(true, '桌面模式已就绪');
      }
      return r;
    },
    getPenaltySeconds: function () { return String(getConfig('mole').penaltySeconds || 30); },
    onHit: function (combo) {
      if (!moleActive) return;
      const c = getConfig('mole');
      const comboValue = Math.max(1, Math.min(100, parseInt(combo, 10) || 1));
      hits=Math.max(hits,Number(combo)||0);
      const pct = Math.min(100, comboValue * 5);
      moleHeld = {
        suction: round((c.maxSuction || 0) * pct / 100),
        vibration: round((c.maxVibration || 0) * pct / 100),
        electric: Math.min(15, round((c.maxElectric || 0) * pct / 100))
      };
      moleSendHeld();
    },
    onMiss: function () { molePenalty(); },
    onForfeit: function () { molePenalty(); },
    onPenaltyEnd: function () {
      moleStopTicker();
      moleHeld = { suction: 0, vibration: 0, electric: 0 };
      if (moleActive) { moleActive = false; stopOutput(); }
    },

    getSnakeConfig: function () { return JSON.stringify(getConfig('snake')); },
    snakeStart: function () { return startMode('snake', '无法开始贪吃蛇'); },
    snakeOutput: output,
    snakeStop: stopOutput,

    getMatch3Config: function () { return JSON.stringify(getConfig('match3')); },
    match3Start: function () { return startMode('match3', '无法开始消消乐'); },
    match3Output: output,
    match3Stop: stopOutput,

    getFlapConfig: function () { return JSON.stringify(getConfig('flap')); },
    flapStart: function () { return startMode('flap', '无法开始扑翅'); },
    flapOutput: output,
    flapStop: stopOutput,

    getJumpConfig: function () { return JSON.stringify(getConfig('jump')); },
    jumpStart: function () { return startMode('jump', '无法开始跳一跳'); },
    jumpOutput: output,
    jumpStop: stopOutput
  };

  function molePenalty() {
    if (!moleActive) return;
    const c = getConfig('mole');
    const factor = Math.max(0, Math.min(100, c.penaltyPercent == null ? 100 : c.penaltyPercent)) / 100;
    moleHeld = {
      suction: round((c.maxSuction || 0) * factor),
      vibration: round((c.maxVibration || 0) * factor),
      electric: Math.min(15, round((c.maxElectric || 0) * factor))
    };
    moleSendHeld();
    if (molePenaltyTimer) clearTimeout(molePenaltyTimer);
    const seconds = Math.max(5, Math.min(120, c.penaltySeconds || 30));
    molePenaltyTimer = setTimeout(function () {
      // 游戏 JS 正常会在同一时刻调用 onPenaltyEnd；这里兜底避免页面异常时残留输出
      moleActive = false;
      moleStopTicker();
      moleHeld = { suction: 0, vibration: 0, electric: 0 };
      stopOutput();
    }, seconds * 1000 + 600);
  }

  function markReady() {
    const st = requestSync('GET', '/api/state', undefined);
    const ready = !!(st && st.ok && st.state && st.state.device && st.state.device.connected);
    const msg = ready ? '桌面模式已就绪' : '尚未连接：请先在「声控台」连接设备或使用模拟模式';
    ['BoboMole', 'BoboSnake', 'BoboMatch3', 'BoboFlap', 'BoboJump'].forEach(function (name) {
      const b = window[name];
      if (b && typeof b.setReady === 'function') {
        try { b.setReady(ready, msg); } catch (e) {}
      }
    });
  }
  window.addEventListener('load', function () { setTimeout(markReady, 120); });
  window.addEventListener('pageshow', function () { setTimeout(markReady, 120); });
  window.addEventListener('beforeunload', function () { try { moleStopTicker(); moleActive = false; stopOutput(); } catch (e) {} });
})();
