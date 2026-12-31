/* 桌面版 EdgeingBridge：把网页游戏的同步桥接到本地 Python 后端。
   token 来自 iframe URL ?token=...（由桌面外壳注入）。 */
(function () {
  'use strict';
  const token = new URLSearchParams(location.search).get('token') || '';

  function headers() {
    const h = { 'Content-Type': 'application/json' };
    if (token) h['X-Access-Token'] = token;
    return h;
  }

  function postSync(path, body) {
    try {
      const xhr = new XMLHttpRequest();
      xhr.open('POST', path, false);
      const h = headers();
      Object.keys(h).forEach(k => xhr.setRequestHeader(k, h[k]));
      xhr.send(JSON.stringify(body || {}));
      let data = {};
      try { data = JSON.parse(xhr.responseText || '{}'); } catch (e) { data = {}; }
      data._http = xhr.status;
      return data;
    } catch (e) {
      return { ok: false, message: '无法连接本地服务：' + (e && e.message ? e.message : e) };
    }
  }

  function postAsync(path, body) {
    try {
      fetch(path, { method: 'POST', headers: headers(), body: JSON.stringify(body || {}) }).catch(() => {});
    } catch (e) { /* ignore */ }
  }

  const bridge = {
    start: function () {
      const r = postSync('/api/desktop/start', { mode: 'edgeing' });
      if (r && r.ok) return 'OK';
      return (r && (r.message || r.error)) || '启动失败：请先在「声控台」连接啵啵贝，或使用模拟模式启动桌面版';
    },
    output: function (suction, vibration, electric) {
      postAsync('/api/desktop/output', { suction: suction, vibration: vibration, electric: electric });
    },
    stop: function () {
      postSync('/api/desktop/stop', { mode: 'edgeing' });
    },
    scrollToTop: function () {
      try { window.scrollTo(0, 0); } catch (e) {}
    }
  };

  if (!window.EdgeingBridge) window.EdgeingBridge = bridge;
})();
