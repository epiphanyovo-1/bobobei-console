/**
 * app.js — 声控台前端
 * 负责：令牌鉴权、WebSocket 状态同步、三路手动滑杆、远程邀请、音频引擎编排。
 */
import { AudioReactive, MOTORS } from './audio.js';

const $ = (id) => document.getElementById(id);
const clamp = (v, a, b) => Math.max(a, Math.min(b, v));
const LS_TOKEN = 'bobobei_token_v1';
const LS_NAME = 'bobobei_name_v1';

class ApiError extends Error {
  constructor(message, status = 0, code = 'error') {
    super(message);
    this.name = 'ApiError';
    this.status = status;
    this.code = code;
  }
}

const app = {
  token: '',
  name: localStorage.getItem(LS_NAME) || '',
  role: null,
  clientId: null,
  server: null,
  ws: null,
  wsOpen: false,
  reconnectTimer: null,
  reconnectDelay: 600,
  source: 'demo',
  audioFile: null,
  // 声控状态机：starting(准备音源) → audioPending(已发 audio_start，等 ack) → audioRunning(持租约发帧)
  starting: false,
  audioPending: false,
  audioRunning: false,
  audioStartTimer: null,
  audioGeneration: 0,
  dragging: new Set(),
  pendingLevels: {},
  configInitialized: false,
  invites: [],
  lastInviteToken: null,
  scanBusy: false,
  connecting: false,
  booted: false,
};

const audio = new AudioReactive({
  onLevels: handleLevels,
  onEnded: (reason) => {
    if (app.audioRunning || app.audioPending) {
      cancelAudioLocal(null);
      if (app.wsOpen) wsSend({ type: 'audio_stop' });
      toast(reason || '音频源已结束，声控已停止', 'warn', 4200);
    }
  },
});
audio.attachCanvas($('viz-canvas'));

// ====================================================================== 小工具
function escapeHtml(value) {
  return String(value ?? '')
    .replaceAll('&', '&amp;')
    .replaceAll('<', '&lt;')
    .replaceAll('>', '&gt;')
    .replaceAll('"', '&quot;')
    .replaceAll("'", '&#039;');
}

function fmtRemaining(expiresAtSec) {
  const ms = expiresAtSec * 1000 - Date.now();
  if (ms <= 0) return '已过期';
  const minutes = Math.ceil(ms / 60000);
  if (minutes >= 120) return `剩 ${(minutes / 60).toFixed(minutes >= 600 ? 0 : 1)} 小时`;
  if (minutes >= 60) return `剩 1 小时`;
  return `剩 ${minutes} 分钟`;
}

function fmtDateTime(expiresAtSec) {
  try {
    return new Date(expiresAtSec * 1000).toLocaleString('zh-CN', { hour12: false, month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit' });
  } catch {
    return '';
  }
}

function toast(message, kind = 'info', ms = 3600) {
  const wrap = $('toast-wrap');
  const el = document.createElement('div');
  el.className = `toast ${kind}`;
  el.textContent = message;
  wrap.appendChild(el);
  while (wrap.children.length > 4) wrap.firstElementChild.remove();
  setTimeout(() => {
    el.classList.add('out');
    setTimeout(() => el.remove(), 240);
  }, ms);
}

async function api(path, { method = 'GET', body } = {}) {
  let res;
  try {
    res = await fetch(path, {
      method,
      cache: 'no-store',
      headers: {
        Authorization: `Bearer ${app.token}`,
        ...(body !== undefined ? { 'Content-Type': 'application/json' } : {}),
      },
      body: body !== undefined ? JSON.stringify(body) : undefined,
    });
  } catch {
    throw new ApiError('无法连接本地服务，请确认服务仍在运行', 0, 'network');
  }
  let data = null;
  try { data = await res.json(); } catch { /* 非 JSON */ }
  if (!res.ok || (data && data.ok === false)) {
    throw new ApiError((data && data.error) || `请求失败（HTTP ${res.status}）`, res.status, (data && data.code) || 'error');
  }
  return data;
}

function wsSend(obj) {
  if (!app.ws || app.ws.readyState !== WebSocket.OPEN) return false;
  try {
    app.ws.send(JSON.stringify(obj));
    return true;
  } catch {
    return false;
  }
}

function updateRangeFill(input) {
  if (!input) return;
  const min = Number(input.min) || 0;
  const max = Number(input.max) || 100;
  const val = Number(input.value) || 0;
  const pct = max > min ? ((val - min) / (max - min)) * 100 : 0;
  input.style.setProperty('--fill', clamp(pct, 0, 100).toFixed(1));
}

// ====================================================================== 启动 / 登录
function captureUrlToken() {
  const url = new URL(location.href);
  const t = url.searchParams.get('token');
  if (t) {
    app.token = t.trim();
    try { localStorage.setItem(LS_TOKEN, app.token); } catch { /* ignore */ }
    url.searchParams.delete('token');
    const q = url.searchParams.toString();
    history.replaceState(null, '', url.pathname + (q ? `?${q}` : '') + url.hash);
  }
}

function showLogin(message = '') {
  $('badges').classList.add('hidden');
  $('main-view').classList.add('hidden');
  $('stop-bar').classList.add('hidden');
  $('login-view').classList.remove('hidden');
  const err = $('login-error');
  if (message) {
    err.textContent = message;
    err.classList.remove('hidden');
  } else {
    err.classList.add('hidden');
  }
  $('login-token').value = '';
  $('login-name').value = app.name || '';
}

function updateSecureWarning() {
  $('secure-warning').classList.toggle('hidden', !!window.isSecureContext);
}

function renderRoleBadge() {
  const el = $('badge-role');
  if (app.role === 'owner') el.textContent = '主人';
  else if (app.role === 'guest') el.textContent = '访客';
  else el.textContent = '—';
}

function renderWsBadge() {
  const dot = $('dot-ws');
  const text = $('ws-text');
  if (app.wsOpen) {
    dot.className = 'dot dot-green';
    text.textContent = '已连接';
  } else if (app.token) {
    dot.className = 'dot dot-amber';
    text.textContent = '重连中…';
  } else {
    dot.className = 'dot dot-gray';
    text.textContent = '离线';
  }
}

async function authenticate() {
  if (!app.token) { showLogin(); return; }
  const data = await api('/api/state');
  app.role = data.role;
  app.server = data.state;
  try { localStorage.setItem(LS_TOKEN, app.token); } catch { /* ignore */ }
  enterMain();
}

function enterMain() {
  $('login-view').classList.add('hidden');
  $('main-view').classList.remove('hidden');
  $('badges').classList.remove('hidden');
  $('stop-bar').classList.remove('hidden');
  document.body.dataset.role = app.role || '';
  renderRoleBadge();
  renderWsBadge();
  if (!app.booted) {
    app.booted = true;
    updateSecureWarning();
  }
  applyServerState(app.server);
  connectWS();
  if (app.role === 'owner') loadInvites();
}

async function boot() {
  captureUrlToken();
  updateSecureWarning();
  if (!app.token) {
    showLogin();
    return;
  }
  try {
    await authenticate();
  } catch (err) {
    if (err instanceof ApiError && err.status === 401) {
      showLogin('令牌无效或已过期。请检查启动终端打印的主人令牌，或重新获取访客邀请链接。');
    } else {
      showLogin(err.message || '无法连接服务');
    }
  }
}

$('login-form').addEventListener('submit', async (ev) => {
  ev.preventDefault();
  const token = $('login-token').value.trim();
  if (!token) {
    $('login-error').textContent = '请输入访问令牌';
    $('login-error').classList.remove('hidden');
    return;
  }
  const name = $('login-name').value.trim().slice(0, 16);
  app.token = token;
  app.name = name;
  try { localStorage.setItem(LS_NAME, name); } catch { /* ignore */ }
  const btn = $('login-submit');
  btn.disabled = true;
  btn.textContent = '验证中…';
  try {
    await authenticate();
  } catch (err) {
    if (err instanceof ApiError && err.status === 401) {
      showLogin('令牌无效或已过期。请检查启动终端打印的主人令牌，或重新获取访客邀请链接。');
    } else {
      showLogin(err.message || '无法连接服务');
    }
  } finally {
    btn.disabled = false;
    btn.textContent = '进入';
  }
});

// ====================================================================== WebSocket
function connectWS() {
  if (!app.token) return;
  if (app.ws && (app.ws.readyState === WebSocket.CONNECTING || app.ws.readyState === WebSocket.OPEN)) return;
  clearTimeout(app.reconnectTimer);
  app.reconnectTimer = null;
  const proto = location.protocol === 'https:' ? 'wss' : 'ws';
  const params = new URLSearchParams({ token: app.token });
  if (app.name) params.set('name', app.name);
  let ws;
  try {
    ws = new WebSocket(`${proto}://${location.host}/ws?${params.toString()}`);
  } catch {
    scheduleReconnect();
    return;
  }
  app.ws = ws;
  ws.onopen = () => {
    if (app.ws !== ws) return;
    app.wsOpen = true;
    app.reconnectDelay = 600;
    renderWsBadge();
  };
  ws.onmessage = (ev) => {
    if (app.ws !== ws) return;
    let msg;
    try { msg = JSON.parse(ev.data); } catch { return; }
    handleMessage(msg);
  };
  ws.onclose = (ev) => {
    if (app.ws !== ws) return;
    app.ws = null;
    app.wsOpen = false;
    renderWsBadge();
    handleSocketClosed(ev);
  };
  ws.onerror = () => { /* onclose 会接着触发 */ };
}

function scheduleReconnect() {
  clearTimeout(app.reconnectTimer);
  app.reconnectTimer = setTimeout(async () => {
    app.reconnectTimer = null;
    if (!app.token) return;
    // 先确认令牌是否仍有效，避免对着 401 无限重连
    try {
      const data = await api('/api/state');
      if (data.state) applyServerState(data.state);
    } catch (err) {
      if (err instanceof ApiError && err.status === 401) {
        showLogin('访问令牌已失效（访客邀请可能已被撤销或服务器已重启），请重新获取链接。');
        return;
      }
    }
    connectWS();
    app.reconnectDelay = Math.min(5000, Math.round(app.reconnectDelay * 1.6));
  }, app.reconnectDelay);
}

function handleSocketClosed(ev) {
  if (ev && ev.code === 4401) {
    cancelAudioLocal(null);
    app.token = '';
    try { localStorage.removeItem(LS_TOKEN); } catch { /* ignore */ }
    showLogin('访客邀请已过期或被主人撤销。');
    return;
  }
  if (app.starting || app.audioPending || app.audioRunning) {
    cancelAudioLocal(null);
    toast('与服务器的连接已断开，本机声控已停止；服务端会在约 1.6 秒内自动归零。', 'error', 5200);
  }
  scheduleReconnect();
}

function handleMessage(msg) {
  if (!msg || typeof msg !== 'object') return;
  switch (msg.type) {
    case 'hello':
      app.clientId = msg.client_id;
      app.role = msg.role;
      app.name = msg.name;
      document.body.dataset.role = app.role;
      renderRoleBadge();
      applyServerState(msg.state);
      break;
    case 'state':
      applyServerState(msg.state);
      break;
    case 'ack':
      if (msg.for === 'audio_start') onAudioLeaseAcquired();
      break;
    case 'error':
      handleServerError(msg);
      break;
    default:
      break;
  }
}

// ====================================================================== 声控状态机
function onAudioLeaseAcquired() {
  if (!app.audioPending) return;
  if (app.audioStartTimer) {
    clearTimeout(app.audioStartTimer);
    app.audioStartTimer = null;
  }
  app.audioPending = false;
  app.audioRunning = true;
  renderAudioUi();
  toast('声控已开启 · 跟随音乐律动', 'success', 2200);
}

function handleLevels(levels) {
  updateOutputMeters(levels);
  if (app.audioRunning && app.wsOpen) {
    wsSend({ type: 'audio_frame', levels });
  }
}

/** 仅停止本机音频引擎与状态（不向服务器发送 audio_stop）。 */
function cancelAudioLocal(message = null) {
  app.audioGeneration += 1;
  if (app.audioStartTimer) {
    clearTimeout(app.audioStartTimer);
    app.audioStartTimer = null;
  }
  const wasActive = app.starting || app.audioPending || app.audioRunning;
  app.starting = false;
  app.audioPending = false;
  app.audioRunning = false;
  try { audio.stop(); } catch { /* ignore */ }
  const player = $('music-player');
  if (player) player.classList.add('hidden');
  if (message) toast(message, 'warn', 4200);
  if (app.server) renderAudioUi();
  return wasActive;
}

async function startAudioFlow() {
  if (app.starting || app.audioPending || app.audioRunning) return;
  const st = app.server;
  if (!st) return;
  if (!st.device.connected) {
    toast('设备未连接：请先连接蓝牙玩具（或使用 --mode simulate）', 'error');
    return;
  }
  if (!app.wsOpen) {
    toast('与服务器的连接已断开，正在重连，请稍候再试', 'error');
    return;
  }
  if (st.audio && st.audio.active) {
    toast(`正在由 ${st.audio.by || '对方'} 进行声控，请先停止`, 'warn');
    return;
  }
  if (app.source === 'file' && !app.audioFile) {
    toast('请先选择音频文件', 'warn');
    renderAudioUi();
    return;
  }
  if (app.source === 'mic' && !sourceSupport('mic')) {
    toast('当前页面无法使用麦克风：请用 HTTPS 或 localhost 打开', 'error', 5000);
    return;
  }
  if (app.source === 'system' && !sourceSupport('system')) {
    toast('当前浏览器不支持系统 / 标签页声音捕获，请换桌面 Chrome / Edge', 'error', 5000);
    return;
  }

  const gen = ++app.audioGeneration;
  app.starting = true;
  renderAudioUi();
  try {
    if (app.source === 'file') {
      await audio.start('file', { file: app.audioFile, audioEl: $('music-player') });
    } else {
      await audio.start(app.source);
    }
  } catch (err) {
    if (gen === app.audioGeneration) {
      app.starting = false;
      try { audio.stop(); } catch { /* ignore */ }
      const player = $('music-player');
      if (player) player.classList.add('hidden');
      toast((err && err.message) || '音源启动失败', 'error', 5400);
      renderAudioUi();
    }
    return;
  }

  // 用户在等待权限弹窗 / 启动期间点了停止或断线
  if (gen !== app.audioGeneration) {
    try { audio.stop(); } catch { /* ignore */ }
    const player = $('music-player');
    if (player) player.classList.add('hidden');
    return;
  }

  app.starting = false;
  app.audioPending = true;
  renderAudioUi();
  if (!wsSend({ type: 'audio_start' })) {
    cancelAudioLocal('连接已断开，无法开启声控');
    return;
  }
  app.audioStartTimer = setTimeout(() => {
    if (app.audioPending) {
      cancelAudioLocal('启动声控超时，请重试');
    }
  }, 4500);
}

function stopAudioByButton() {
  const wasLocal = app.starting || app.audioPending || app.audioRunning;
  cancelAudioLocal(null);
  if (app.wsOpen) {
    wsSend({ type: 'audio_stop' });
    toast(wasLocal ? '声控已停止，正在归零' : '已请求停止对方的声控并归零', 'info', 2200);
  } else {
    api('/api/stop', { method: 'POST' })
      .then((data) => { if (data.state) applyServerState(data.state); toast('已发送停止指令', 'info'); })
      .catch((err) => toast(`停止请求失败：${err.message}。请立即用机身按键关机`, 'error', 6000));
  }
}

function handleServerError(msg) {
  const code = msg.code || 'error';
  const message = msg.message || '服务器返回错误';
  const local = app.starting || app.audioPending || app.audioRunning;
  if (code === 'audio_busy' || code === 'audio_not_active' || code === 'audio_expired') {
    if (local) {
      cancelAudioLocal(null);
      toast(message, 'warn', 4600);
    } else if (code === 'audio_busy') {
      toast(message, 'warn', 3800);
    }
    return;
  }
  if (code === 'device_offline' || code === 'write_failed') {
    if (local) cancelAudioLocal(null);
    toast(message, 'error', Math.max(4800, Math.min(9000, message.length * 110)));
    return;
  }
  if (code === 'token_expired') {
    // 服务端随后会以 4401 关闭连接，交给 handleSocketClosed 统一处理
    toast(message, 'error', 4200);
    return;
  }
  if (code === 'bad_request' || code === 'server_error' || code === 'forbidden' || code === 'unauthorized') {
    toast(message, 'error', 4200);
  }
}

// ====================================================================== 状态应用
function applyServerState(st) {
  if (!st || typeof st !== 'object') return;
  app.server = st;
  const d = st.device;
  const au = st.audio || { active: false };
  const lv = st.levels;

  // --- 声控租约同步 ---
  if (app.audioPending && au.active && au.client_id === app.clientId) {
    // 以防 ack 丢失：状态广播也能确认租约
    onAudioLeaseAcquired();
  } else if (app.audioPending && au.active && au.client_id !== app.clientId) {
    cancelAudioLocal('声控已由对方开始，本机已取消');
  }
  if (app.audioRunning) {
    if (!au.active || au.client_id !== app.clientId) {
      cancelAudioLocal('声控会话已结束或被接管，本机已停止');
    } else if (!d.connected) {
      cancelAudioLocal('设备已断开，声控已停止');
    }
  }

  // --- 引擎限幅配置 ---
  audio.setCaps(st.audio_caps);
  if (!app.configInitialized) {
    initAudioConfig(st);
    app.configInitialized = true;
  }

  // --- 横幅 ---
  const warning = d.warning;
  $('device-warning').classList.toggle('hidden', !warning);
  if (warning) $('device-warning-text').textContent = warning;

  // --- 顶栏徽章 ---
  const dotDevice = $('dot-device');
  const deviceText = $('device-badge-text');
  if (d.connected) {
    dotDevice.className = `dot ${d.simulated ? 'dot-amber' : 'dot-green'}`;
    deviceText.textContent = d.simulated ? '模拟设备运行中' : (d.bridged ? '蓝牙桥已就绪' : '蓝牙已连接');
  } else {
    dotDevice.className = 'dot dot-gray';
    deviceText.textContent = d.bridged ? '等待蓝牙桥' : '设备未连接';
  }

  // --- 手动控制 ---
  const audioActive = !!au.active;
  const locked = audioActive || app.starting || app.audioPending || app.audioRunning;
  for (const m of MOTORS) {
    const range = $(`range-${m}`);
    const max = Number(st.caps[m]) || 0;
    range.max = String(max);
    $(`cap-${m}`).textContent = `上限 ${max}`;
    if (!app.dragging.has(m)) {
      range.value = String(clamp(Number(lv[m]) || 0, 0, max));
      $(`val-${m}`).textContent = String(clamp(Number(lv[m]) || 0, 0, max));
    } else {
      $(`val-${m}`).textContent = range.value;
    }
    updateRangeFill(range);
    const motorEl = document.querySelector(`.motor[data-motor="${m}"]`);
    if (motorEl) {
      motorEl.classList.toggle('is-live', Number(lv[m]) > 0);
      motorEl.classList.toggle('is-locked', locked);
    }
    const disabled = !d.connected || locked || !app.wsOpen;
    range.disabled = disabled;
    range.setAttribute('aria-disabled', disabled ? 'true' : 'false');
  }

  const lockNote = $('manual-lock-note');
  const lockText = $('manual-lock-text');
  if (locked) {
    lockNote.classList.remove('hidden');
    if (app.starting || app.audioPending || app.audioRunning || (audioActive && au.client_id === app.clientId)) {
      lockText.textContent = '音频律动进行中，滑杆暂时由声控接管';
    } else if (audioActive) {
      lockText.textContent = `正在由 ${au.by || '远程访客'} 进行声控，滑杆已锁定`;
    }
  } else {
    lockNote.classList.add('hidden');
  }
  const modePill = $('control-mode-pill');
  if (locked) {
    modePill.textContent = '声控接管';
    modePill.className = 'pill pill-live';
  } else if (d.connected) {
    modePill.textContent = app.role === 'guest' ? '访客可调' : '就绪';
    modePill.className = 'pill pill-soft';
  } else {
    modePill.textContent = '未连接';
    modePill.className = 'pill pill-soft';
  }

  // 非本机声控时，输出表直接反映服务器上的实时值；本机声控由 onLevels 高频刷新
  if (!(app.audioRunning || app.audioPending)) {
    updateOutputMeters(lv);
  }

  // --- 设备卡 & 音频 UI ---
  if (app.role === 'owner') updateDeviceCard(st);
  syncAudioSettingsUi(st);
  renderAudioUi();
}

function updateOutputMeters(levels) {
  if (!levels) return;
  for (const m of MOTORS) {
    const v = clamp(Math.round(Number(levels[m]) || 0), 0, 100);
    const valEl = $(`aout-val-${m}`);
    const barEl = $(`aout-bar-${m}`);
    if (!valEl || !barEl) continue;
    valEl.textContent = String(v);
    const cap = Math.max(1, Number(app.server && app.server.caps && app.server.caps[m]) || 100);
    barEl.style.width = `${clamp((v / cap) * 100, 0, 100).toFixed(1)}%`;
  }
}

function initAudioConfig(st) {
  const caps = st.audio_caps;
  const defaults = {
    suction: { max: Math.min(85, caps.suction), enabled: true },
    vibration: { max: Math.min(70, caps.vibration), enabled: true },
    electric: { max: Math.min(10, caps.electric), enabled: false },
  };
  for (const m of MOTORS) {
    const maxInput = $(`am-${m}`);
    maxInput.max = String(caps[m]);
    maxInput.value = String(defaults[m].max);
    $(`amv-${m}`).textContent = String(defaults[m].max);
    $(`ae-${m}`).checked = defaults[m].enabled;
    updateRangeFill(maxInput);
  }
  const sens = parseFloat($('audio-sensitivity').value) || 1;
  const vol = parseInt($('audio-volume').value, 10);
  $('sens-val').textContent = `${sens.toFixed(2)}×`;
  $('vol-val').textContent = `${vol}%`;
  updateRangeFill($('audio-sensitivity'));
  updateRangeFill($('audio-volume'));
  audio.setConfig({
    sensitivity: sens,
    volume: vol,
    max: { suction: defaults.suction.max, vibration: defaults.vibration.max, electric: defaults.electric.max },
    enabled: { suction: true, vibration: true, electric: false },
  });
  $('electric-warning').classList.add('hidden');
}

function syncAudioSettingsUi(st) {
  // 服务器限幅可能随配置变化：把控件上限和引擎配置对齐
  const caps = st.audio_caps;
  for (const m of MOTORS) {
    const maxInput = $(`am-${m}`);
    if (Number(maxInput.max) !== Number(caps[m])) {
      maxInput.max = String(caps[m]);
      const cur = Math.min(Number(maxInput.value) || 0, caps[m]);
      maxInput.value = String(cur);
      $(`amv-${m}`).textContent = String(cur);
      audio.setConfig({ max: { [m]: cur } });
    }
    const cfgVal = audio.config.max[m];
    if (Number(maxInput.value) !== cfgVal) {
      maxInput.value = String(cfgVal);
      $(`amv-${m}`).textContent = String(cfgVal);
    }
    updateRangeFill(maxInput);
    const chk = $(`ae-${m}`);
    if (chk.checked !== !!audio.config.enabled[m]) chk.checked = !!audio.config.enabled[m];
    updateRangeFill($(`ae-${m}`));
  }
  $('electric-warning').classList.toggle('hidden', !audio.config.enabled.electric);
  $('electric-hard-cap').textContent = String(caps.electric);
}

function sourceSupport(type) {
  if (type === 'demo' || type === 'file') return true;
  if (type === 'mic') {
    return !!(window.isSecureContext && navigator.mediaDevices && navigator.mediaDevices.getUserMedia);
  }
  if (type === 'system') {
    return !!(navigator.mediaDevices && navigator.mediaDevices.getDisplayMedia);
  }
  return false;
}

function renderAudioUi() {
  const st = app.server;
  if (!st) return;
  const d = st.device;
  const au = st.audio || { active: false };
  const audioActive = !!au.active;
  const audioMine = audioActive && au.client_id === app.clientId;
  const localStarting = app.starting;
  const localPending = app.audioPending;
  const localRunning = app.audioRunning;
  const localBusy = localStarting || localPending || localRunning;

  // 状态胶囊
  const pill = $('audio-pill');
  if (localPending) {
    pill.textContent = '启动中…';
    pill.className = 'pill pill-warm';
  } else if (localRunning) {
    pill.textContent = '声控中';
    pill.className = 'pill pill-live';
  } else if (localStarting) {
    pill.textContent = '准备音源…';
    pill.className = 'pill pill-warm';
  } else if (audioActive && !audioMine) {
    pill.textContent = `由 ${au.by || '访客'} 声控中`;
    pill.className = 'pill pill-remote';
  } else {
    pill.textContent = '未开启';
    pill.className = 'pill pill-soft';
  }

  // 可视化空闲层
  const idleEl = $('viz-idle');
  idleEl.classList.toggle('hidden', localRunning || localPending || localStarting);
  const idleLabel = idleEl.querySelector('span');
  if (idleLabel) {
    idleLabel.textContent = (audioActive && !audioMine && !localBusy)
      ? '对方正在声控 · 实时输出见上方滑杆'
      : '等待音源 · 选择下方音源后开启声控';
  }

  // 音源 tabs
  const micOk = sourceSupport('mic');
  const sysOk = sourceSupport('system');
  $('tab-mic').classList.toggle('is-disabled', !micOk);
  $('tab-system').classList.toggle('is-disabled', !sysOk);
  document.querySelectorAll('.source-tab').forEach((btn) => {
    btn.disabled = localBusy;
    btn.classList.toggle('active', btn.dataset.source === app.source);
  });
  document.querySelectorAll('.source-panel').forEach((panel) => {
    panel.classList.toggle('hidden', panel.id !== `source-panel-${app.source}`);
  });

  // 播放器只在本地音乐声控活动时显示
  const player = $('music-player');
  if (player) {
    const showPlayer = app.source === 'file' && localBusy && app.audioFile;
    player.classList.toggle('hidden', !showPlayer);
  }
  const fileInput = $('file-input');
  if (fileInput) fileInput.disabled = localBusy;
  const filePick = $('file-pick');
  if (filePick) filePick.style.opacity = localBusy ? '0.5' : '1';

  // 远程声控提示
  const remoteNote = $('audio-remote-note');
  if (audioActive && !audioMine && !localBusy) {
    remoteNote.textContent = `正在由 ${au.by || '远程访客'} 用声音控制设备，实时输出见上方滑杆。你也可以随时点击「停止对方的声控并归零」。`;
    remoteNote.classList.remove('hidden');
  } else {
    remoteNote.classList.add('hidden');
  }

  // 按钮
  const startBtn = $('btn-audio-start');
  const stopBtn = $('btn-audio-stop');
  const label = $('audio-start-label');
  if (localStarting) {
    startBtn.classList.remove('hidden');
    startBtn.disabled = true;
    startBtn.classList.add('is-busy');
    label.textContent = '正在启动…';
    stopBtn.classList.add('hidden');
  } else if (localPending || localRunning) {
    startBtn.classList.add('hidden');
    startBtn.classList.remove('is-busy');
    stopBtn.classList.remove('hidden');
    stopBtn.textContent = '停止声控并归零';
  } else if (audioActive && !audioMine) {
    startBtn.classList.remove('hidden');
    startBtn.classList.add('is-busy');
    startBtn.disabled = true;
    label.textContent = '对方声控中';
    stopBtn.classList.remove('hidden');
    stopBtn.textContent = '停止对方的声控并归零';
  } else {
    startBtn.classList.remove('hidden');
    startBtn.classList.remove('is-busy');
    const supported = sourceSupport(app.source);
    const needFile = app.source === 'file' && !app.audioFile;
    startBtn.disabled = !d.connected || !app.wsOpen || !supported || needFile;
    label.textContent = '开启声控';
    stopBtn.classList.add('hidden');
  }

  // 提示语
  const hint = $('audio-start-hint');
  let hintText = '先连接设备，再选音源并点击开启。声控运行期间请保持本页在前台、屏幕常亮。';
  if (localRunning) {
    hintText = '声控进行中：本页在本地分析频谱，约每秒 14 次把三路强度发给服务器。请保持本页在前台、屏幕常亮。';
  } else if (localPending || localStarting) {
    hintText = '正在申请声控会话并启动音源…';
  } else if (!d.connected) {
    hintText = '设备未连接：请先在右侧「蓝牙设备」中连接（或使用 --mode simulate 模拟演示）。';
  } else if (app.source === 'mic' && !micOk) {
    hintText = '麦克风需要 HTTPS 或 localhost 环境；当前页面不可用。可改用「本地音乐」或「演示节拍」。';
  } else if (app.source === 'system' && !sysOk) {
    hintText = '当前浏览器不支持捕获系统 / 标签页声音；请改用桌面版 Chrome / Edge，或改用「本地音乐」。';
  } else if (app.source === 'file' && !app.audioFile) {
    hintText = '请先选择一段音频文件，然后点击「开启声控」。';
  } else if (audioActive && !audioMine) {
    hintText = '对方正在主持声控；如果你也想控制，请先停止当前声控。';
  } else if (app.source === 'system') {
    hintText = '点击开启后，在弹窗里选择正在放音乐的标签页/屏幕，并确认勾选「分享音频」。';
  } else if (app.source === 'mic') {
    hintText = '点击开启后允许麦克风权限，把手机外放音量调大；手机切到其他 App 时浏览器可能暂停拾音。';
  }
  hint.textContent = hintText;
  updateAudioSettingsVisibility();
}

function updateAudioSettingsVisibility() {
  // 没有权限时 visual idle 文案可稍微变化（保持简单）
}

// ====================================================================== 设备卡
function updateDeviceCard(st) {
  if (app.role !== 'owner') return;
  const d = st.device;
  const mode = d.mode;
  const connected = !!d.connected;

  $('ble-actions').classList.toggle('hidden', !(mode === 'ble' && !connected));
  $('sim-actions').classList.toggle('hidden', !(mode === 'simulate' && !connected));
  $('web-actions').classList.toggle('hidden', mode !== 'web');
  $('btn-disconnect').classList.toggle('hidden', !connected || app.connecting);

  $('device-mode-sub').textContent = mode === 'ble'
    ? '连接你的啵啵贝 Pro（电脑蓝牙）'
    : mode === 'simulate'
      ? '模拟设备 · 无需真实硬件'
      : 'Web Bluetooth 蓝牙桥';
  const pill = $('device-pill');
  if (connected) {
    pill.textContent = mode === 'simulate' ? '模拟运行中' : '已连接';
    pill.className = `pill ${mode === 'simulate' ? 'pill-warm' : 'pill-live'}`;
  } else {
    pill.textContent = mode === 'web' ? '等待桥接' : '未连接';
    pill.className = 'pill pill-soft';
  }

  const statusEl = $('device-status-text');
  if (connected) {
    const nm = escapeHtml(d.name || 'SOSEXY');
    const addr = d.address ? `<span class="addr">${escapeHtml(d.address)}</span>` : '';
    if (mode === 'simulate') {
      statusEl.innerHTML = `<b>${nm}</b> 在线。所有指令只记录、不发送真实蓝牙，适合演示与验收。${addr}`;
    } else if (mode === 'web') {
      statusEl.innerHTML = `<b>${nm}</b> 已通过蓝牙桥接页连接。桥接页需要保持打开；离开会触发归零与断开。${addr}`;
    } else {
      statusEl.innerHTML = `<b>${nm}</b> 已连接并已归零，可以开始控制。${addr}`;
    }
  } else if (mode === 'ble') {
    statusEl.textContent = '未连接。确认玩具已开机、没有被官方 App 或其他蓝牙页面占用，然后扫描附近的 SOSEXY 设备。';
  } else if (mode === 'simulate') {
    statusEl.textContent = '模拟设备已断开。点击下方按钮重新连接。';
  } else {
    statusEl.textContent = '蓝牙桥未连接：点击下方打开桥接页，用支持 Web Bluetooth 的浏览器选择 SOSEXY 并连接。';
  }

  const hint = $('device-mode-hint');
  if (mode === 'ble') {
    hint.textContent = '扫描约 6 秒；也可点「直连 SOSEXY」由电脑自动按广播名搜索。需要电脑带蓝牙并已开启。';
  } else if (mode === 'simulate') {
    hint.textContent = '模拟模式不触碰真实硬件，但远程、声控、限幅、掉线归零等逻辑都会真实运行。';
  } else if (mode === 'web') {
    hint.textContent = '桥接页需 Web Bluetooth：桌面 Chrome / Edge、Android Chrome 或 iOS Bluefy；必须 HTTPS 或 localhost。';
  }

  const bridgeLink = $('link-bridge');
  if (bridgeLink) bridgeLink.href = `/bridge.html?token=${encodeURIComponent(app.token)}`;

  if (connected) {
    const box = $('scan-results');
    if (box && !box.classList.contains('hidden')) {
      box.classList.add('hidden');
      box.innerHTML = '';
    }
  }
  // 连接中不要让状态刷新把按钮重新点亮
  if (app.connecting) {
    ['btn-scan', 'btn-auto', 'btn-sim-connect'].forEach((id) => { const b = $(id); if (b) b.disabled = true; });
  }
}

async function scanDevices() {
  if (app.scanBusy || app.connecting) return;
  app.scanBusy = true;
  const btn = $('btn-scan');
  const box = $('scan-results');
  btn.disabled = true;
  btn.classList.add('is-busy');
  btn.textContent = '扫描中…';
  box.classList.remove('hidden');
  box.innerHTML = '<div class="scan-empty">正在扫描附近 BLE 设备，约 6 秒…</div>';
  try {
    const data = await api('/api/scan', { method: 'POST' });
    renderScanResults(data.devices || []);
  } catch (err) {
    box.classList.add('hidden');
    box.innerHTML = '';
    toast(err.message || '扫描失败', 'error', 4800);
  } finally {
    app.scanBusy = false;
    btn.disabled = false;
    btn.classList.remove('is-busy');
    btn.textContent = '扫描附近设备';
  }
}

function renderScanResults(devices) {
  const box = $('scan-results');
  box.innerHTML = '';
  box.classList.remove('hidden');
  if (!devices.length) {
    const empty = document.createElement('div');
    empty.className = 'scan-empty';
    empty.textContent = '没有发现设备。请确认玩具已开机、离电脑足够近，并关闭官方 App 的蓝牙连接后重试。';
    box.appendChild(empty);
    return;
  }
  for (const dev of devices) {
    const item = document.createElement('button');
    item.type = 'button';
    item.className = `scan-item${dev.likely ? ' is-target' : ''}`;
    const rssi = typeof dev.rssi === 'number' ? `${dev.rssi} dBm` : '—';
    item.innerHTML = `<div class="scan-main"><b>${escapeHtml(dev.name || '(未命名设备)')}${dev.likely ? '<span class="scan-tag">SOSEXY</span>' : ''}</b><small>${escapeHtml(dev.address || '')} · ${escapeHtml(rssi)}</small></div><span class="scan-go">连接</span>`;
    item.addEventListener('click', () => connectDevice(dev.address || null));
    box.appendChild(item);
  }
}

async function connectDevice(address) {
  if (app.connecting) return;
  app.connecting = true;
  const ids = ['btn-scan', 'btn-auto', 'btn-sim-connect'];
  const prev = {};
  ids.forEach((id) => { const b = $(id); if (b) { prev[id] = b.textContent; b.disabled = true; } });
  document.querySelectorAll('.scan-item').forEach((b) => { b.disabled = true; });
  renderAudioUi();
  try {
    const body = address ? { address } : {};
    const data = await api('/api/connect', { method: 'POST', body });
    if (data.state) applyServerState(data.state);
    toast('设备已连接并已归零', 'success', 2600);
    const box = $('scan-results');
    if (box) { box.classList.add('hidden'); box.innerHTML = ''; }
  } catch (err) {
    toast(err.message || '连接失败', 'error', 5600);
  } finally {
    app.connecting = false;
    ids.forEach((id) => { const b = $(id); if (b) { b.disabled = false; if (prev[id] != null) b.textContent = prev[id]; } });
    document.querySelectorAll('.scan-item').forEach((b) => { b.disabled = false; });
    if (app.server) updateDeviceCard(app.server);
    renderAudioUi();
  }
}

async function disconnectDevice() {
  if (app.connecting) return;
  app.connecting = true;
  renderAudioUi();
  try {
    const data = await api('/api/disconnect', { method: 'POST' });
    if (data.state) applyServerState(data.state);
    toast('已断开设备（断开前已尝试归零）', 'info', 2800);
  } catch (err) {
    toast(err.message || '断开失败', 'error', 4600);
  } finally {
    app.connecting = false;
    if (app.server) updateDeviceCard(app.server);
    renderAudioUi();
  }
}

// ====================================================================== 远程邀请
function inviteUrl(token) {
  return `${location.origin}/?token=${encodeURIComponent(token)}`;
}

function isPrivateOrLocalOrigin() {
  const host = location.hostname;
  if (host === 'localhost' || host === '127.0.0.1' || host === '[::1]' || host === '::1') return true;
  if (/^10\./.test(host) || /^192\.168\./.test(host) || /^172\.(1[6-9]|2\d|3[01])\./.test(host)) return true;
  if (/\.local$/i.test(host)) return true;
  return false;
}

async function copyText(text) {
  try {
    if (navigator.clipboard && window.isSecureContext) {
      await navigator.clipboard.writeText(text);
      return true;
    }
  } catch { /* fallback */ }
  try {
    const ta = document.createElement('textarea');
    ta.value = text;
    ta.setAttribute('readonly', '');
    ta.style.position = 'fixed';
    ta.style.top = '-1000px';
    ta.style.opacity = '0';
    document.body.appendChild(ta);
    ta.select();
    let ok = false;
    try { ok = document.execCommand('copy'); } catch { ok = false; }
    ta.remove();
    return ok;
  } catch {
    return false;
  }
}

async function createInvite() {
  const btn = $('btn-invite');
  btn.disabled = true;
  btn.classList.add('is-busy');
  btn.textContent = '生成中…';
  try {
    const data = await api('/api/invite', { method: 'POST', body: { ttl_minutes: 720 } });
    app.lastInviteToken = data.token;
    $('invite-link').value = inviteUrl(data.token);
    $('invite-result').classList.remove('hidden');
    let meta = `有效期至 ${fmtDateTime(data.expires_at)}（约 12 小时）· 可随时在下方撤销`;
    if (isPrivateOrLocalOrigin()) meta += ' · 当前是本机/局域网地址；外网远程请用 HTTPS 隧道地址打开后再生成链接';
    $('invite-expiry').textContent = meta;
    await loadInvites();
    toast('邀请链接已生成，复制发给对方即可', 'success', 2800);
  } catch (err) {
    toast(err.message || '生成邀请失败', 'error', 4200);
  } finally {
    btn.disabled = false;
    btn.classList.remove('is-busy');
    btn.textContent = '生成远程邀请链接';
  }
}

async function loadInvites() {
  if (app.role !== 'owner') return;
  try {
    const data = await api('/api/invites');
    app.invites = data.invites || [];
    renderInvites();
  } catch { /* 忽略：主流程不受影响 */ }
}

function renderInvites() {
  const list = $('invite-list');
  list.innerHTML = '';
  if (!app.invites.length) return;
  for (const inv of app.invites) {
    const item = document.createElement('div');
    item.className = 'invite-item';
    const info = document.createElement('span');
    info.className = 'inv-info';
    info.innerHTML = `<b>访客 #${escapeHtml(inv.token.slice(0, 4))}</b> · ${escapeHtml(fmtRemaining(inv.expires_at))}`;
    const actions = document.createElement('span');
    actions.className = 'inv-actions';
    const copyBtn = document.createElement('button');
    copyBtn.type = 'button';
    copyBtn.className = 'mini-btn';
    copyBtn.textContent = '复制';
    copyBtn.addEventListener('click', async () => {
      const ok = await copyText(inviteUrl(inv.token));
      toast(ok ? '邀请链接已复制' : '复制失败，请手动选择链接复制', ok ? 'success' : 'error', 2200);
    });
    const revokeBtn = document.createElement('button');
    revokeBtn.type = 'button';
    revokeBtn.className = 'mini-btn danger';
    revokeBtn.textContent = '撤销';
    revokeBtn.addEventListener('click', () => revokeInvite(inv.token));
    actions.append(copyBtn, revokeBtn);
    item.append(info, actions);
    list.appendChild(item);
  }
}

async function revokeInvite(token) {
  try {
    await api('/api/invites/revoke', { method: 'POST', body: { token } });
    if (app.lastInviteToken === token) {
      app.lastInviteToken = null;
      $('invite-result').classList.add('hidden');
    }
    await loadInvites();
    toast('已撤销该访客邀请，对应连接会被断开', 'info', 2600);
  } catch (err) {
    toast(err.message || '撤销失败', 'error', 3800);
  }
}

// ====================================================================== 事件绑定
function bindEvents() {
  // --- 手动滑杆 ---
  const sendThrottle = {
    suction: { last: 0, timer: null },
    vibration: { last: 0, timer: null },
    electric: { last: 0, timer: null },
  };

  function queueSet(motor, level, force = false) {
    app.pendingLevels[motor] = level;
    const s = sendThrottle[motor];
    const fire = () => {
      if (s.timer) { clearTimeout(s.timer); s.timer = null; }
      s.last = performance.now();
      const v = app.pendingLevels[motor];
      if (!wsSend({ type: 'set', motor, level: v })) {
        toast('与服务器的连接已断开，未能发送调节', 'error', 3200);
      }
    };
    const elapsed = performance.now() - s.last;
    if (force || elapsed >= 45) fire();
    else if (!s.timer) {
      s.timer = setTimeout(() => { s.timer = null; fire(); }, Math.max(1, 45 - elapsed));
    }
  }

  for (const motor of MOTORS) {
    const range = $(`range-${motor}`);
    range.addEventListener('input', () => {
      if (range.disabled) return;
      const v = clamp(Math.round(Number(range.value) || 0), 0, Number(range.max) || 100);
      $(`val-${motor}`).textContent = String(v);
      updateRangeFill(range);
      queueSet(motor, v, false);
    });
    range.addEventListener('pointerdown', () => {
      if (!range.disabled) app.dragging.add(motor);
    });
    const finish = () => {
      if (app.dragging.delete(motor) && !range.disabled) {
        queueSet(motor, Math.round(Number(range.value) || 0), true);
      }
    };
    range.addEventListener('pointerup', finish);
    range.addEventListener('pointercancel', () => app.dragging.delete(motor));
    range.addEventListener('change', () => {
      if (!range.disabled) queueSet(motor, Math.round(Number(range.value) || 0), true);
    });
    range.addEventListener('blur', () => app.dragging.delete(motor));
  }
  window.addEventListener('pointerup', () => {
    if (!app.dragging.size) return;
    for (const motor of Array.from(app.dragging)) {
      app.dragging.delete(motor);
      const range = $(`range-${motor}`);
      if (range && !range.disabled) queueSet(motor, Math.round(Number(range.value) || 0), true);
    }
  });

  // --- 全部停止 ---
  $('btn-stop').addEventListener('click', async () => {
    cancelAudioLocal(null);
    if (wsSend({ type: 'stop' })) {
      toast('已发送全部停止', 'success', 1800);
      return;
    }
    try {
      const data = await api('/api/stop', { method: 'POST' });
      if (data.state) applyServerState(data.state);
      toast('已通过 HTTP 发送停止指令', 'success', 2200);
    } catch (err) {
      toast(`停止请求失败：${err.message}。请立即用机身按键关机`, 'error', 6500);
    }
  });

  // --- 音源 tabs ---
  document.querySelectorAll('.source-tab').forEach((btn) => {
    btn.addEventListener('click', () => {
      if (app.starting || app.audioPending || app.audioRunning) {
        toast('声控进行中，请先停止后再切换音源', 'warn', 2600);
        return;
      }
      const src = btn.dataset.source;
      if (src && src !== app.source) {
        app.source = src;
        renderAudioUi();
      }
    });
  });

  $('file-input').addEventListener('change', (ev) => {
    const file = ev.target.files && ev.target.files[0];
    if (!file) return;
    if (app.starting || app.audioPending || app.audioRunning) {
      toast('声控进行中，请先停止后再更换音频文件', 'warn');
      ev.target.value = '';
      return;
    }
    app.audioFile = file;
    $('file-name').textContent = `${file.name} · ${(file.size / 1048576).toFixed(1)} MB`;
    const player = $('music-player');
    player.classList.add('hidden');
    renderAudioUi();
  });

  // --- 设置 ---
  $('audio-sensitivity').addEventListener('input', (ev) => {
    const v = parseFloat(ev.target.value) || 1;
    $('sens-val').textContent = `${v.toFixed(2)}×`;
    updateRangeFill(ev.target);
    audio.setConfig({ sensitivity: v });
  });
  $('audio-volume').addEventListener('input', (ev) => {
    const v = parseInt(ev.target.value, 10) || 0;
    $('vol-val').textContent = `${v}%`;
    updateRangeFill(ev.target);
    audio.setConfig({ volume: v });
  });
  for (const m of MOTORS) {
    const chk = $(`ae-${m}`);
    chk.addEventListener('change', () => {
      const on = chk.checked;
      audio.setConfig({ enabled: { [m]: on } });
      if (m === 'electric') {
        $('electric-warning').classList.toggle('hidden', !on);
        if (on && !(app.audioRunning || app.audioPending)) {
          toast('电流声控已启用：只会在高频瞬态触发短脉冲，请从低限幅试起', 'warn', 4200);
        }
      }
    });
    const maxInput = $(`am-${m}`);
    maxInput.addEventListener('input', () => {
      const cap = audio.caps[m];
      const v = clamp(Math.round(Number(maxInput.value) || 0), 0, cap);
      maxInput.value = String(v);
      $(`amv-${m}`).textContent = String(v);
      updateRangeFill(maxInput);
      audio.setConfig({ max: { [m]: v } });
    });
    updateRangeFill(chk);
    updateRangeFill(maxInput);
  }

  // --- 声控按钮 ---
  $('btn-audio-start').addEventListener('click', startAudioFlow);
  $('btn-audio-stop').addEventListener('click', stopAudioByButton);

  // --- 设备 ---
  $('btn-scan').addEventListener('click', scanDevices);
  $('btn-auto').addEventListener('click', () => connectDevice(null));
  $('btn-sim-connect').addEventListener('click', () => connectDevice(null));
  $('btn-disconnect').addEventListener('click', disconnectDevice);

  // --- 邀请 ---
  $('btn-invite').addEventListener('click', createInvite);
  $('btn-copy-invite').addEventListener('click', async () => {
    const link = $('invite-link').value;
    if (!link) return;
    const ok = await copyText(link);
    toast(ok ? '邀请链接已复制' : '复制失败，请手动选择链接复制', ok ? 'success' : 'error', 2400);
  });

  window.addEventListener('resize', () => audio.renderIdle());
  window.addEventListener('blur', () => {
    for (const motor of Array.from(app.dragging)) {
      app.dragging.delete(motor);
    }
  });
}

bindEvents();
boot();

// 调试 / 自动化测试钩子（只暴露已经在前端内存里的音频引擎与页面状态）
window.__bobobei = { audio, app };
