'use strict';
/* ============================================================
   啵啵贝 · 寸止游戏（女性向）— 纯前端版
   仅网页前端：按钮控制的是游戏内的节奏/节拍状态，不含蓝牙通信。
   ============================================================ */

const $ = (s, el = document) => el.querySelector(s);
const $$ = (s, el = document) => [...el.querySelectorAll(s)];
const MIN_BPM = 60;
const MAX_BPM = 150;
const STOP_METRONOME_BPM = 40;   // 停模式：节拍器继续，但固定降到 40 拍/分

/* ---------------- 难度（保留原版四档；停模式只由玩家触发，自动流程不再出「停」指示） ---------------- */
const DIFF = {
  easy:   { label:'简单', fast:0.60, slow:0.40, allow:85 },
  normal: { label:'普通', fast:0.73, slow:0.27, allow:70 },
  hard:   { label:'困难', fast:0.82, slow:0.18, allow:50 },
  oni:    { label:'鬼',   fast:0.89, slow:0.11, allow:30 },
};

/* ---------------- 最后（保留原版六种收尾） ---------------- */
const ENDINGS = {
  lottery:    { label:'抽选',       hint:'到时间后抽签：按当前许可率决定「可以了」还是「憋着」。' },
  allow:      { label:'一定允许',   hint:'到时间后一定「可以了」。' },
  deny:       { label:'一定憋着',   hint:'到时间后一定「憋着」。' },
  handsfree:  { label:'放手高潮',   hint:'到时间后抽签；抽中许可时，以「放手」的方式结束——不用碰，让啵啵贝带你到最后。' },
  continuous: { label:'连续（不限次数）', hint:'到时间后一定许可，还可以点「再来一次」接着来，不限次数。' },
  extension:  { label:'延长战',     hint:'到时间后抽签；若憋着，可以进入 +3 分钟的延长战，忍住次数保留。' },
};

/* ---------------- 啵啵贝相关指示词池（已删除「停下」与「只碰前端」类指示；可编辑 / 新增 / 删除自定义词） ---------------- */
let customWordSeq = 0;   // 自定义指示词 id 序号

const WORDS = {
  fast: [
    { word:'开始',   flavor:'跟着节拍来，很好……',       bpm:100 },
    { word:'含住',   flavor:'把啵啵贝含好，让它带着你走。', bpm:110 },
    { word:'再快点', flavor:'节奏提上来，但别越过那条线。', bpm:124 },
    { word:'贴紧',   flavor:'贴紧一点，让吮吸跟上拍子。',   bpm:130 },
    { word:'让它动', flavor:'放松，把身体交给它。',         bpm:136 },
    { word:'跟着它', flavor:'一拍一下，跟着啵啵贝的节奏。', bpm:142 },
    { word:'别松口', flavor:'就这样，很好……再坚持一下。',   bpm:118 },
    { word:'加快',   flavor:'快起来了，忍住，别急着去。',   bpm:148 },
  ].map((w, i) => ({ ...w, id: 'fast-' + (i + 1) })),
  slow: [
    { word:'慢下来', flavor:'慢一点，让感觉慢慢堆起来。', bpm:72 },
    { word:'慢慢来', flavor:'含着它，别急着去。',         bpm:76 },
    { word:'轻一点', flavor:'把节奏放慢，吊着就好。',     bpm:68 },
    { word:'吊着',   flavor:'就泡在这份感觉里，慢慢呼吸。', bpm:64 },
    { word:'慢慢含', flavor:'一拍一下，把呼吸放慢。',     bpm:80 },
  ].map((w, i) => ({ ...w, id: 'slow-' + (i + 1) })),
};

const WORD_TYPES = ['fast', 'slow'];
function totalWordCount() {
  return WORD_TYPES.reduce((n, t) => n + WORDS[t].length, 0);
}

/* 每条指示词可单独调节的三通道强度（0–100），纯前端保存；后续接入玩具时直接读取 */
const WORD_CHANNELS = [
  { key: 'suction',   label: '吮吸' },
  { key: 'vibration', label: '震动' },
  { key: 'electric',  label: '电击' },
];
const WORD_INTENSITY_DEFAULTS = {
  fast: { suction: 80, vibration: 40, electric: 0 },
  slow: { suction: 40, vibration: 15, electric: 0 },
};
/* 每条指示词的节拍频率（拍/分）可单独设置，范围与底部滑杆一致：60–150；自定义词默认值： */
const WORD_DEFAULT_BPM = { fast: 120, slow: 76 };

/* 结算奖励默认参数（可在设置 →「结算强度」中修改）：强度 0–100，持续 0–120 秒，0 表示该路不参与 */
const SETTLEMENT_DEFAULTS = {
  suction:   { strength: 60, duration: 10 },
  vibration: { strength: 30, duration: 10 },
  electric:  { strength: 0,  duration: 0  },
};
const SETTLEMENT_CHANNELS = [
  { key: 'suction',   label: '吮吸', cap: 'Suction' },
  { key: 'vibration', label: '震动', cap: 'Vibration' },
  { key: 'electric',  label: '电击', cap: 'Electric' },
];

/* 节拍器第四声「哒」的五种候选音色（可在主页右上角「第四声试听」里逐一试听挑选） */
const DA_VARIANTS = [
  { id: 'wood',  name: '清脆木鱼', desc: '木质、短促、清亮' },
  { id: 'rim',   name: '鼓边响指', desc: '噪声颗粒更多，像响指 / 鼓边' },
  { id: 'bell',  name: '小铃铛',   desc: '带金属泛音与余韵，明亮清脆' },
  { id: 'snare', name: '干脆小鼓', desc: '有一点沙沙的军鼓边，颗粒更厚' },
  { id: 'tick',  name: '电子滴答', desc: '极短的高频滴答，干净利落（默认）' },
];

/* ---------------- 状态 ---------------- */
const S = {
  running:false,
  totalSec:600,
  remainSec:600,
  mode:'auto',            // auto | manual | stop | ended
  auto:null,              // {type, word, flavor, bpm, dur, remain, label}
  manualBpm:100,
  manualKind:'',          // slow | sprint | slider
  label:'快速',
  word:'开始',
  prevWord:'准备',
  flavor:'跟着节拍来，很好……',
  edges:0,
  sliderBpm:100,
  lastNonZeroBpm:100,

  /* 设置（对应原版：时间 / 难度 / 最后） */
  durationMode:'fixed',   // fixed | custom | random
  durationMin:10,
  customMin:12,
  difficulty:'normal',
  ending:'lottery',
  extended:false,
  round:1,                   // 连续模式当前轮次
  disabledWords:new Set(),   // 被关掉的指示词，键为 "type:id"（默认为空 = 全部启用）
  wordIntensity:{},          // 每条指示词的强度： "type:id" -> { suction, vibration, electric } (0–100)
  daVariant:'tick',          // 第四声「哒」的音色：wood | rim | bell | snare | tick（默认电子滴答）
  toyOutput:{ suction:0, vibration:0, electric:0 }, // 当前应下发给啵啵贝的强度；停模式 / 手动 / 非运行恒为 0
  settlement: JSON.parse(JSON.stringify(SETTLEMENT_DEFAULTS)),
  settlementActive: false,
  settlementRun: null,

  timer:null,
  beatTimer:null,
  beatRestart:null,
  drawTimer:null,
  revealTimer:null,
  confettiTimer:null,
  toyPulseTimer:null,
  settlementTimer:null,
  lastTs:0,
};

let els = {};
let actx = null;
let toastTimer = null;
let lastWordShown = '';

/* ---------------- 工具 ---------------- */
const clamp = (v, a, b) => Math.max(a, Math.min(b, v));
const randInt = (a, b) => Math.floor(a + Math.random() * (b - a + 1));
const formatTime = sec => {
  sec = Math.max(0, Math.floor(sec));
  return String(Math.floor(sec / 60)).padStart(2, '0') + ':' + String(sec % 60).padStart(2, '0');
};
const speedLabelFor = bpm => {
  if (bpm <= 0) return '停止';
  if (bpm >= 115) return '快速';
  if (bpm >= 85) return '中速';
  return '慢速';
};
/* 基础许可率随难度；每次「我快到了」+5%，最多 +20%，封顶 100% */
const allowedRate = () => Math.min(100, DIFF[S.difficulty].allow + Math.min(20, S.edges * 5));

function toast(msg) {
  els.toast.textContent = msg;
  els.toast.classList.add('show');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => els.toast.classList.remove('show'), 1800);
}

/* ---------------- 音频（节拍器：每 4 拍循环「咚 · 咚 · 咚 · 哒」） ---------------- */
let noiseBuf = null;

function initAudio() {
  try {
    if (!actx) actx = new (window.AudioContext || window.webkitAudioContext)();
    if (actx.state === 'suspended') actx.resume();
  } catch (e) {}
}

/* 第 1–3 拍：低频「咚」（第一拍略重）；第 4 拍：高频「哒」 */
function beatVoice(index) {
  const pos = ((index % 4) + 4) % 4;
  if (pos === 3) return { kind: 'da' };
  /* 手机外放「咚」声加大（原 0.33/0.26/0.29），仍留出余量不削波 */
  return { kind: 'dong', gain: pos === 0 ? 0.62 : pos === 1 ? 0.50 : 0.56 };
}

function getNoiseBuffer() {
  if (!actx) return null;
  if (!noiseBuf) {
    const len = Math.max(1, Math.floor(actx.sampleRate * 0.12));
    noiseBuf = actx.createBuffer(1, len, actx.sampleRate);
    const data = noiseBuf.getChannelData(0);
    for (let i = 0; i < len; i++) data[i] = Math.random() * 2 - 1;
  }
  return noiseBuf;
}

/* 「咚」：正弦低频下滑 150 → 58Hz，带鼓皮般的快速衰减 */
function playDong(t, peak) {
  const osc = actx.createOscillator();
  const g = actx.createGain();
  osc.type = 'sine';
  osc.frequency.setValueAtTime(150, t);
  osc.frequency.exponentialRampToValueAtTime(58, t + 0.12);
  g.gain.setValueAtTime(0.0001, t);
  g.gain.exponentialRampToValueAtTime(peak, t + 0.006);
  g.gain.exponentialRampToValueAtTime(0.0001, t + 0.28);
  osc.connect(g).connect(actx.destination);
  osc.start(t);
  osc.stop(t + 0.30);

  /* 少量二次谐波，让「咚」有厚度而不发闷 */
  const osc2 = actx.createOscillator();
  const g2 = actx.createGain();
  osc2.type = 'triangle';
  osc2.frequency.setValueAtTime(210, t);
  osc2.frequency.exponentialRampToValueAtTime(90, t + 0.09);
  g2.gain.setValueAtTime(0.0001, t);
  g2.gain.exponentialRampToValueAtTime(peak * 0.30, t + 0.004);
  g2.gain.exponentialRampToValueAtTime(0.0001, t + 0.11);
  osc2.connect(g2).connect(actx.destination);
  osc2.start(t);
  osc2.stop(t + 0.13);
}

/* ---------- 第四声「哒」的五种候选音色 ---------- */
/* 通用：短促音调敲击（可带下滑），指数衰减 */
function toneHit(t, type, f0, f1, sweep, peak, attack, decay) {
  const osc = actx.createOscillator();
  const g = actx.createGain();
  osc.type = type;
  osc.frequency.setValueAtTime(f0, t);
  if (f1 && f1 !== f0) osc.frequency.exponentialRampToValueAtTime(f1, t + sweep);
  g.gain.setValueAtTime(0.0001, t);
  g.gain.exponentialRampToValueAtTime(peak, t + attack);
  g.gain.exponentialRampToValueAtTime(0.0001, t + decay);
  osc.connect(g).connect(actx.destination);
  osc.start(t);
  osc.stop(t + decay + 0.02);
}
/* 通用：噪声颗粒（带通 / 高通 + 指数衰减） */
function noiseHit(t, filterType, freq, q, peak, decay) {
  const buf = getNoiseBuffer();
  if (!buf) return;
  const src = actx.createBufferSource();
  src.buffer = buf;
  const f = actx.createBiquadFilter();
  f.type = filterType;
  f.frequency.value = freq;
  f.Q.value = q;
  const g = actx.createGain();
  g.gain.setValueAtTime(peak, t);
  g.gain.exponentialRampToValueAtTime(0.0001, t + decay);
  src.connect(f).connect(g).connect(actx.destination);
  src.start(t);
  src.stop(t + decay + 0.01);
}

/* A · 清脆木鱼：高频短促三角波主体 + 亮泛音 + 高频噪声颗粒 */
function daWood(t) {
  toneHit(t, 'triangle', 1350, 820, 0.028, 0.20, 0.0015, 0.075);
  toneHit(t, 'sine', 2600, 1800, 0.02, 0.075, 0.001, 0.045);
  noiseHit(t, 'bandpass', 3600, 0.9, 0.11, 0.035);
}

/* B · 鼓边响指：极短噪声裂点 + 快速下滑音头 */
function daRim(t) {
  toneHit(t, 'triangle', 1900, 1250, 0.012, 0.12, 0.0012, 0.045);
  noiseHit(t, 'bandpass', 2900, 0.7, 0.17, 0.028);
  noiseHit(t, 'highpass', 5200, 0.7, 0.05, 0.015);
}

/* C · 小铃铛：不谐和泛音快速衰减，明亮且带一点余韵 */
function daBell(t) {
  toneHit(t, 'sine', 2100, 2100, 0.001, 0.13, 0.002, 0.24);
  toneHit(t, 'sine', 3180, 3180, 0.001, 0.085, 0.002, 0.17);
  toneHit(t, 'sine', 4780, 4780, 0.001, 0.045, 0.0015, 0.10);
  noiseHit(t, 'bandpass', 5200, 1.0, 0.035, 0.02);
}

/* D · 干脆小鼓：较低音头 + 稍厚、稍长的噪声颗粒 */
function daSnare(t) {
  toneHit(t, 'triangle', 980, 540, 0.025, 0.13, 0.0015, 0.085);
  noiseHit(t, 'bandpass', 2300, 0.65, 0.15, 0.06);
  noiseHit(t, 'highpass', 4000, 0.7, 0.045, 0.03);
}

/* E · 电子滴答：极短高频，干净利落 */
function daTick(t) {
  toneHit(t, 'sine', 3300, 2300, 0.01, 0.15, 0.001, 0.03);
  toneHit(t, 'sine', 5200, 5200, 0.001, 0.05, 0.001, 0.016);
  noiseHit(t, 'highpass', 6500, 0.7, 0.05, 0.012);
}

/* 按当前选择或指定 id 播放第四声 */
function playDa(t, variant) {
  const id = variant || S.daVariant || 'tick';
  if (id === 'rim') return daRim(t);
  if (id === 'bell') return daBell(t);
  if (id === 'snare') return daSnare(t);
  if (id === 'tick') return daTick(t);
  return daWood(t);
}

function playClick(beatIndex = 0) {
  if (!actx) return;
  try {
    const t = actx.currentTime + 0.001;
    const voice = beatVoice(beatIndex);
    if (voice.kind === 'dong') playDong(t, voice.gain);
    else playDa(t);
  } catch (e) {}
}

/* ---------------- 视图 ---------------- */
/* ---------------- 背景主题：菜单黑粉 / 继续红白 / 慢一点橙白 / 停蓝白 ---------------- */
function currentTheme() {
  if (!els.gameView || !els.gameView.classList.contains('active')) return 'menu';
  if (S.mode === 'stop') return 'blue';                              // 停：蓝白渐变
  if (S.mode === 'manual' && S.manualKind === 'slow') return 'orange'; // 慢一点：橙白渐变
  return 'red';                                                      // 继续 / 自动等正常状态：红白渐变
}
function applyTheme() {
  const theme = currentTheme();
  if (document.body.dataset.theme !== theme) document.body.dataset.theme = theme;
}

function showView(name) {
  ['start', 'game', 'result'].forEach(v => {
    const node = document.getElementById('view-' + v);
    if (node) node.classList.toggle('active', v === name);
  });
  /* 紧急停止按钮只在游戏中 / 结算中显示，主页隐藏 */
  if (els.btnEmergency) els.btnEmergency.classList.toggle('hidden', name === 'start');
  /* 浏览器标签标题：游戏进行中显示剩余时间，其它页面恢复默认标题 */
  if (name !== 'game') document.title = '啵啵贝 · 寸止游戏';
  applyTheme();
}

/* ---------------- 当前节拍 ---------------- */
/* 控制节奏（驱动刺激/指示的速度）：停模式下为 0 */
function controlBpm() {
  if (!S.running) return 0;
  if (S.mode === 'auto') return S.auto ? S.auto.bpm : 0;
  if (S.mode === 'manual') return S.manualBpm;
  return 0; // stop
}
/* 节拍器实际速度：停模式仍以 40 拍/分继续播放节拍器（但啵啵贝输出为 0） */
function effectiveBpm() {
  if (!S.running) return 0;
  if (S.mode === 'stop') return STOP_METRONOME_BPM;
  return controlBpm();
}
/* 啵啵贝输出基准强度：自动/手动阶段取当前指示词的三通道强度；
   停模式 / 未运行 / 已结束为 0。实际输出在节拍点做节拍脉冲（频率 = 当前节拍 BPM）。 */
function toyOutputForCurrent() {
  if (!S.running || S.mode === 'stop' || S.mode === 'ended') return { suction:0, vibration:0, electric:0 };
  if (S.auto) {
    const key = S.auto.type + ':' + (S.auto.id || '');
    const d = S.wordIntensity[key] || WORD_INTENSITY_DEFAULTS[S.auto.type];
    return { suction: d.suction, vibration: d.vibration, electric: d.electric };
  }
  return { suction:0, vibration:0, electric:0 };
}

/* ---------------- Android 原生桥：寸止模式输出 ----------------
   只有原生侧处于「寸止模式」页且直连蓝牙就绪时 start() 才返回 OK；
   之后的 output() 才会下发。停模式 / 手动 / 非运行由 S.toyOutput 归零。 */
function edgeingBridge() {
  try { return window.EdgeingBridge || null; } catch (e) { return null; }
}
function emitToyOutput() {
  const b = edgeingBridge();
  if (!b || typeof b.output !== 'function') return;
  const o = S.toyOutput || {};
  try { b.output(Math.max(0, Math.min(100, o.suction | 0)), Math.max(0, Math.min(100, o.vibration | 0)), Math.max(0, Math.min(100, o.electric | 0))); } catch (e) {}
}
function requestEdgeingStart() {
  const b = edgeingBridge();
  if (!b || typeof b.start !== 'function') return 'OK';
  try { return String(b.start() || 'OK'); } catch (e) { return '寸止模式启动失败：' + (e && e.message ? e.message : e); }
}
function requestEdgeingStop() {
  const b = edgeingBridge();
  if (!b || typeof b.stop !== 'function') return;
  try { b.stop(); } catch (e) {}
}

/* 战绩：把本局结果（结局/忍住次数/是否允许）交给 Android 原生层落账 */
function reportEdgeingStats(extra) {
  const b = edgeingBridge();
  if (!b || typeof b.stats !== 'function') return;
  try {
    const payload = Object.assign({
      edges: S.edges | 0,
      ending: S.ending || '',
      round: S.round | 0,
      running: !!S.running,
      interrupted: false,
      allowed: false
    }, extra || {});
    b.stats(JSON.stringify(payload));
  } catch (e) {}
}

/* 节拍联动：每个节拍点输出设定强度（高位），拍间回落到 35% 低位（电击回落到 0，
   保持短脉冲安全特性）。高/低切换周期 = 当前 BPM，所以玩具运动频率跟着节拍器走。 */
function emitBeatToyPulse(periodMs) {
  clearTimeout(S.toyPulseTimer);
  S.toyPulseTimer = null;
  if (!S.running || S.mode === 'stop' || S.mode === 'ended') return;
  const base = toyOutputForCurrent();
  if (base.suction <= 0 && base.vibration <= 0 && base.electric <= 0) {
    S.toyOutput = { suction:0, vibration:0, electric:0 };
    emitToyOutput();
    return;
  }
  S.toyOutput = { suction: base.suction, vibration: base.vibration, electric: base.electric };
  emitToyOutput();
  const period = Math.max(120, periodMs || 600);
  const offMs = Math.max(70, Math.round(period * 0.55));
  S.toyPulseTimer = setTimeout(() => {
    if (!S.running || S.mode === 'stop' || S.mode === 'ended') return;
    const b = toyOutputForCurrent();
    S.toyOutput = {
      suction: Math.round(b.suction * 0.35),
      vibration: Math.round(b.vibration * 0.35),
      electric: 0
    };
    emitToyOutput();
  }, offMs);
}

/* ---------------- 结算强度 / 结算阶段 ---------------- */
function settlementSummaryText() {
  const c = S.settlement;
  return '吮' + c.suction.strength + '/' + c.suction.duration + 's · 震' + c.vibration.strength + '/' + c.vibration.duration + 's · 电' + c.electric.strength + '/' + c.electric.duration + 's';
}
function updateSettlementSummary() {
  if (els.settlementSummary) els.settlementSummary.textContent = settlementSummaryText();
}
function renderSettlementUi() {
  SETTLEMENT_CHANNELS.forEach(({ key, cap }) => {
    const c = S.settlement[key];
    const sEl = document.getElementById('settle' + cap + 'Strength');
    const sVal = document.getElementById('settle' + cap + 'StrengthVal');
    const dEl = document.getElementById('settle' + cap + 'Duration');
    const dVal = document.getElementById('settle' + cap + 'DurationVal');
    if (sEl) sEl.value = String(c.strength);
    if (sVal) sVal.textContent = String(c.strength);
    if (dEl) dEl.value = String(c.duration);
    if (dVal) dVal.textContent = c.duration + ' 秒';
  });
  updateSettlementSummary();
}
function openSettlementModal() {
  renderSettlementUi();
  if (els.settlementModal) els.settlementModal.classList.remove('hidden');
  const list = document.getElementById('settlementList');
  if (list) list.scrollTop = 0;
  const b = edgeingBridge();
  if (b && typeof b.scrollToTop === 'function') {
    try { b.scrollToTop(); } catch (e) {}
  }
}
function closeSettlementModal() {
  if (els.settlementModal) els.settlementModal.classList.add('hidden');
}
function cancelSettlement() {
  clearInterval(S.settlementTimer);
  S.settlementTimer = null;
  S.settlementActive = false;
  S.settlementRun = null;
  S.toyOutput = { suction:0, vibration:0, electric:0 };
  emitToyOutput();
  if (els.resultSettlement) els.resultSettlement.classList.add('hidden');
}
function settlementTick() {
  if (!S.settlementActive || !S.settlementRun) return;
  const now = performance.now();
  const out = { suction:0, vibration:0, electric:0 };
  const labels = [];
  let any = false;
  SETTLEMENT_CHANNELS.forEach(({ key, label }) => {
    const rem = (S.settlementRun.ends[key] || 0) - now;
    const lvl = S.settlementRun.levels[key] || 0;
    if (rem > 0 && lvl > 0) {
      out[key] = lvl;
      any = true;
      labels.push(label + ' ' + Math.ceil(rem / 1000) + 's');
    }
  });
  S.toyOutput = out;
  emitToyOutput();
  if (els.resultSettlementTimers) els.resultSettlementTimers.textContent = labels.join(' · ');
  if (!any) {
    S.settlementActive = false;
    clearInterval(S.settlementTimer);
    S.settlementTimer = null;
    S.settlementRun = null;
    S.toyOutput = { suction:0, vibration:0, electric:0 };
    emitToyOutput();
    if (els.resultSettlementTitle) els.resultSettlementTitle.textContent = '结算完成';
    if (els.resultSettlementTimers) els.resultSettlementTimers.textContent = '所有通道已到点停止';
  }
}
function startSettlement() {
  clearInterval(S.settlementTimer);
  S.settlementTimer = null;
  const cfg = S.settlement;
  const parts = SETTLEMENT_CHANNELS.filter(({ key }) => (cfg[key].strength || 0) > 0 && (cfg[key].duration || 0) > 0);
  if (!parts.length) {
    cancelSettlement();
    return;
  }
  const startAt = performance.now();
  const ends = {}, levels = {};
  SETTLEMENT_CHANNELS.forEach(({ key }) => {
    ends[key] = startAt + (cfg[key].duration || 0) * 1000;
    levels[key] = cfg[key].strength || 0;
  });
  S.settlementRun = { startAt, ends, levels };
  S.settlementActive = true;
  if (els.resultSettlement) els.resultSettlement.classList.remove('hidden');
  if (els.resultSettlementTitle) els.resultSettlementTitle.textContent = '结算中';
  settlementTick();
  if (S.settlementActive) S.settlementTimer = setInterval(settlementTick, 80);
}

/* ---------------- 渲染 ---------------- */
/* 中央提示行：自动阶段额外显示“本段剩余 N 秒”（当前这条指示还剩多久切换） */
function metaText() {
  const bpm = effectiveBpm();
  if (S.mode === 'auto' && S.auto) {
    return S.label + ' · ' + bpm + ' 拍/分 · 本段剩余 ' + Math.max(0, Math.ceil(S.auto.remain)) + ' 秒';
  }
  return S.label + ' · ' + bpm + ' 拍/分';
}

function render() {
  if (S.word !== lastWordShown) {
    lastWordShown = S.word;
    els.bigWord.style.animation = 'none';
    void els.bigWord.offsetWidth;
    els.bigWord.style.animation = '';
  }

  const bpm = effectiveBpm();

  els.bigWord.textContent = S.word;
  els.ghostWord.textContent = S.prevWord || '';
  els.metaLine.textContent = metaText();
  els.flavorLine.textContent = S.flavor;
  els.edgesLine.textContent = '忍住 ' + S.edges + ' 次';

  /* 停模式节拍器固定 40 拍/分：显示 40，但滑杆与记住的“上一个控制速度”保持不变 */
  if (S.mode !== 'stop' && bpm > 0) {
    S.sliderBpm = clamp(bpm, MIN_BPM, MAX_BPM);
    S.lastNonZeroBpm = bpm;
  }
  els.bpmVal.textContent = String(bpm);
  els.bpmSlider.value = String(S.sliderBpm);
  const p = ((S.sliderBpm - MIN_BPM) / (MAX_BPM - MIN_BPM)) * 100;
  els.bpmSlider.style.setProperty('--p', p.toFixed(1) + '%');

  /* 同步“应下发给啵啵贝的强度”：停模式等非自动状态下为 0 */
  S.toyOutput = toyOutputForCurrent();
  emitToyOutput();

  els.gameView.dataset.mode = S.mode;
  els.modeText.textContent = S.mode === 'auto' ? '自动' : S.mode === 'manual' ? '手动' : '已停';

  els.btnContinue.classList.toggle('active', S.mode === 'auto');
  els.btnSlower.classList.toggle('active', S.mode === 'manual' && S.manualKind === 'slow');
  els.btnStop.classList.toggle('active', S.mode === 'stop');
  els.btnSprint.classList.toggle('active', S.mode === 'manual' && S.manualKind === 'sprint');

  els.hintLine.textContent =
    S.mode === 'auto' ? 'TA 在带你，想自己来就点上面' :
    S.mode === 'manual' ? '现在由你来带节奏，点「开始」交还给 TA' :
    '已经停下来了，点「开始」让 TA 接着带你';

  /* 停模式：底部大按钮从「我快到了」变成「我忍住了」，再点一下回到正常模式 */
  const inStop = S.mode === 'stop';
  els.btnEdge.classList.toggle('recovered', inStop);
  els.edgeLabel.textContent = inStop ? '我忍住了' : '我快到了';

  /* 按当前状态切换背景主题 */
  applyTheme();
}

function renderClock() {
  const remain = Math.max(0, S.remainSec);
  els.timeLeft.textContent = formatTime(Math.ceil(remain));
  const elapsed = S.totalSec - remain;
  const p = clamp((elapsed / S.totalSec) * 100, 0, 100);
  els.timeDot.style.left = p + '%';
  /* 剩余时间同步到浏览器标签标题，切到别的标签也能看到 */
  if (els.gameView.classList.contains('active')) {
    document.title = '剩余 ' + els.timeLeft.textContent + ' · 啵啵贝寸止游戏';
  }
}

/* ---------------- 节拍器 ---------------- */
function pulseBeat() {
  els.beatBars.classList.remove('beat');
  void els.beatBars.offsetWidth;
  els.beatBars.classList.add('beat');
}
function restartBeats() {
  clearInterval(S.beatTimer);
  S.beatTimer = null;
  clearTimeout(S.toyPulseTimer);
  S.toyPulseTimer = null;
  if (!S.running) return;
  const bpm = effectiveBpm();
  if (bpm <= 0) return;
  const periodMs = 60000 / bpm;
  /* 每次（重新）起拍都从「咚」开始，四拍一循环：咚 · 咚 · 咚 · 哒 */
  let beatIndex = 0;
  const beat = () => { playClick(beatIndex); beatIndex++; pulseBeat(); emitBeatToyPulse(periodMs); };
  beat();
  S.beatTimer = setInterval(beat, periodMs);
}
function scheduleBeats() {
  clearTimeout(S.beatRestart);
  S.beatRestart = setTimeout(restartBeats, 140);
}

/* ---------------- 指示词切换 ---------------- */
function setWord(word, flavor, label) {
  if (word !== S.word) S.prevWord = S.word;
  S.word = word;
  S.flavor = flavor;
  S.label = label;
}

/* 自选指示词：只返回仍被启用的词（按稳定 id 记录启用状态，改文案不会丢设置） */
function enabledPool() {
  const pool = {};
  WORD_TYPES.forEach(t => {
    pool[t] = WORDS[t].filter(w => !S.disabledWords.has(t + ':' + w.id));
  });
  return pool;
}
function enabledTotal(pool) {
  pool = pool || enabledPool();
  return WORD_TYPES.reduce((n, t) => n + pool[t].length, 0);
}
function pickWordFrom(arr, avoidId) {
  if (arr.length <= 1) return arr[0];
  let w, guard = 0;
  do { w = arr[randInt(0, arr.length - 1)]; } while (w.id === avoidId && ++guard < 30);
  return w;
}
/* 在仍有关联词的类别中，按难度权重重新归一化抽取类别 */
function pickEnabledType(pool) {
  const d = DIFF[S.difficulty];
  const types = WORD_TYPES.filter(t => pool[t].length > 0);
  const total = types.reduce((s, t) => s + d[t], 0);
  let r = Math.random() * total;
  for (const t of types) {
    r -= d[t];
    if (r < 0) return t;
  }
  return types[types.length - 1];
}

/* 读取某条指示词设定的节拍频率（60–150）；无效时回退到类型默认值 */
function wordBpmOf(type, w) {
  const raw = Math.round(+((w || {}).bpm));
  const v = Number.isFinite(raw) && raw > 0 ? raw : WORD_DEFAULT_BPM[type];
  return clamp(v, MIN_BPM, MAX_BPM);
}

/* 自动流程只产出 快速 / 慢速（且只用被启用、未被删除的指示词）；BPM 完全取自该词在设置里的节拍频率 */
function makeAutoPhase(prev) {
  const pool = enabledPool();
  const type = pickEnabledType(pool);
  const w = pickWordFrom(pool[type], prev ? prev.id : '');
  const bpm = wordBpmOf(type, w);
  const dur = type === 'fast' ? randInt(12, 20) : randInt(9, 15);
  const label = type === 'fast' ? '快速' : '慢速';
  return { id: w.id, type, word: w.word, flavor: w.flavor, bpm, dur, remain: dur, label };
}

/* 每局第一个阶段：若「开始」（fast-1）仍启用则用它（即使改了文案也用它），否则从已启用词里按难度权重挑；
   初始阶段的 BPM 同样取自该词设置的节拍频率 */
function makeInitialPhase() {
  const pool = enabledPool();
  let type, w;
  const pref = pool.fast.find(x => x.id === 'fast-1');
  if (pref) {
    type = 'fast'; w = pref;
  } else {
    type = pickEnabledType(pool);
    w = pool[type][randInt(0, pool[type].length - 1)];
  }
  const bpm = wordBpmOf(type, w);
  const dur = type === 'fast' ? randInt(14, 20) : randInt(10, 15);
  const label = type === 'fast' ? '快速' : '慢速';
  return { id: w.id, type, word: w.word, flavor: w.flavor, bpm, dur, remain: dur, label };
}

function nextAutoPhase() {
  const nx = makeAutoPhase(S.auto);
  S.auto = nx;
  setWord(nx.word, nx.flavor, nx.label);
  render();
  restartBeats();
}

/* ---------------- 自动控制：原有控制逻辑 ---------------- */
function resumeAuto() {
  if (!S.running) return;
  if (S.mode === 'auto') { toast('正在由 TA 带着节奏'); return; }
  if (!S.auto) return;
  S.mode = 'auto';
  S.manualKind = '';
  setWord(S.auto.word, S.auto.flavor, S.auto.label);
  render();
  restartBeats();
}

/* ---------------- 手动降速 ---------------- */
function slower() {
  if (!S.running) return;
  let base = controlBpm();
  if (base <= 0) base = S.lastNonZeroBpm || 100;
  const next = clamp(base - 10, MIN_BPM, MAX_BPM);
  S.mode = 'manual';
  S.manualKind = 'slow';
  S.manualBpm = next;
  setWord('慢一点', '慢一点，把节奏压下来，别急着去。', speedLabelFor(next));
  render();
  scheduleBeats();
}

/* ---------------- 冲刺（手动最高速） ---------------- */
function sprint() {
  if (!S.running) return;
  S.mode = 'manual';
  S.manualKind = 'sprint';
  S.manualBpm = MAX_BPM;
  setWord('冲刺', '冲到最快——忍不住就按「我快到了」。', '冲刺');
  render();
  restartBeats();
}

/* ---------------- 停模式（仅由玩家点「我快到了」或「停」触发） ---------------- */
function enterStop(countEdge) {
  if (!S.running) return;
  if (S.mode === 'stop') return;
  if (countEdge) S.edges++;
  const flavor = countEdge
    ? '告诉 TA 了……先停下，深呼吸，等那一阵退下去。'
    : '先停下来，深呼吸，等那一阵退下去。';
  setWord('停', flavor, '停止');
  S.mode = 'stop';
  if (countEdge) {
    els.btnEdge.classList.remove('fired');
    void els.btnEdge.offsetWidth;
    els.btnEdge.classList.add('fired');
  }
  render();
  /* 停模式：节拍器继续播放，但降到 40 拍/分；S.toyOutput 已在 render 中归零，不触发啵啵贝运动 */
  restartBeats();
}

/* ---------------- 计时循环 ---------------- */
function tick() {
  if (!S.running) return;
  const now = performance.now();
  if (!S.lastTs) S.lastTs = now;
  let dt = (now - S.lastTs) / 1000;
  S.lastTs = now;
  if (dt < 0) dt = 0;
  if (dt > 0.6) dt = 0.6;

  S.remainSec -= dt;

  if (S.mode === 'auto' && S.auto) {
    S.auto.remain -= dt;
    if (S.auto.remain <= 0) nextAutoPhase();
  }

  if (S.remainSec <= 0) { endGame(); return; }
  /* 自动阶段的本段剩余秒数每秒刷新；停 / 手动模式保持原样 */
  els.metaLine.textContent = metaText();
  renderClock();
}

/* ---------------- 开始 / 结束 ---------------- */
function clearTimers() {
  cancelSettlement();
  clearInterval(S.timer); S.timer = null;
  clearInterval(S.beatTimer); S.beatTimer = null;
  clearTimeout(S.beatRestart); S.beatRestart = null;
  clearTimeout(S.drawTimer); S.drawTimer = null;
  clearTimeout(S.revealTimer); S.revealTimer = null;
  clearTimeout(S.confettiTimer); S.confettiTimer = null;
  clearTimeout(S.toyPulseTimer); S.toyPulseTimer = null;
  if (els.confetti) els.confetti.innerHTML = '';
}

function startGame(minutes) {
  const startMessage = requestEdgeingStart();
  if (startMessage !== 'OK') { toast(startMessage); return; }
  clearTimers();
  S.totalSec = Math.round(minutes * 60);
  S.remainSec = S.totalSec;
  S.edges = 0;
  S.extended = false;
  S.lastTs = 0;
  S.mode = 'auto';
  S.manualKind = '';
  S.manualBpm = 100;
  S.sliderBpm = 100;
  S.lastNonZeroBpm = 100;
  const first = makeInitialPhase();
  S.prevWord = '准备';
  S.word = first.word;
  S.flavor = first.flavor;
  S.label = first.label;
  lastWordShown = '';
  S.auto = first;
  S.running = true;

  showView('game');
  render();
  renderClock();
  restartBeats();
  S.timer = setInterval(tick, 100);
}

function startGameFromSettings() {
  let minutes;
  if (S.durationMode === 'random') minutes = randInt(5, 20);
  else if (S.durationMode === 'custom') minutes = clamp(S.customMin, 1, 120);
  else minutes = S.durationMin;
  startGame(minutes);
}

/* 延长战：+3 分钟，忍住次数保留 */
function startExtension() {
  const startMessage = requestEdgeingStart();
  if (startMessage !== 'OK') { toast(startMessage); return; }
  clearTimers();
  S.totalSec = 180;
  S.remainSec = 180;
  S.lastTs = 0;
  S.mode = 'auto';
  S.manualKind = '';
  S.manualBpm = 100;
  S.sliderBpm = 100;
  S.lastNonZeroBpm = 100;
  const first = makeInitialPhase();
  S.prevWord = '延长战';
  S.word = first.word;
  S.flavor = first.id === 'fast-1' ? '延长战开始——再坚持三分钟，你还有机会。' : first.flavor;
  S.label = first.label;
  lastWordShown = '';
  S.auto = first;
  S.extended = true;
  S.running = true;

  showView('game');
  render();
  renderClock();
  restartBeats();
  S.timer = setInterval(tick, 100);
}

/* 结算结果：六种「最后」各自一套结算文案 / 奖励卡 / 按钮（抽选在动画落定后调用） */
function settleResult(allowed, rate, handsFree, isLottery) {
  const ending = S.ending;
  const canExtend = ending === 'extension' && !allowed && !S.extended;
  const canAgain = allowed && ending === 'continuous';

  /* 详情元素复位 */
  els.drawStage.classList.add('hidden');
  els.resTitle.classList.remove('hidden');
  els.resFlavor.classList.remove('hidden');
  els.resultStats.classList.remove('hidden');
  els.backStartBtn.classList.remove('hidden');
  els.resultView.dataset.ending = ending;
  els.resultView.dataset.result = allowed ? 'allow' : 'deny';

  /* 默认：结算三件套 */
  let kicker = '结算';
  let title = allowed ? '可以了' : '憋着';
  let flavor = '';
  let rewardLabel = '结算';
  let rewardValue = allowed ? '可以了' : '憋着';
  let rewardNote = '';
  let rewardResult = allowed ? 'allow' : 'deny';

  if (isLottery) {
    /* 1. 抽选：中签 / 未中签 */
    kicker = allowed ? '抽选结果 · 中签' : '抽选结果 · 未中签';
    flavor = allowed
      ? '抽中了！做得很好，现在不用忍了……'
      : '这次没抽中。忍住了也算数，下次再来。';
    rewardLabel = allowed ? '抽选奖励' : '抽选结果';
    rewardValue = allowed ? '可以了' : '憋着';
    rewardNote = (allowed ? '奖励已生效' : '未中签') + ' · 最终许可率 ' + rate + '%';
  } else if (ending === 'allow') {
    /* 2. 一定允许：必得许可 */
    kicker = '结算 · 一定允许';
    flavor = '从一开始就定好了——这次一定允许。做得很好，现在不用忍了……';
    rewardLabel = '许可奖励';
    rewardValue = '可以了';
    rewardNote = '一定允许 · 最终许可率 ' + rate + '%';
  } else if (ending === 'deny') {
    /* 3. 一定憋着：必得憋着 */
    kicker = '结算 · 一定憋着';
    flavor = '从一开始就说好了：憋着。忍住了也算数，下次再来。';
    rewardLabel = '结算结果';
    rewardValue = '憋着';
    rewardNote = '一定憋着 · 最终许可率 ' + rate + '%';
  } else if (ending === 'handsfree') {
    /* 4. 放手高潮：抽签决定是否许可；许可时以放手方式结束 */
    if (allowed) {
      kicker = '时间到 · 放手高潮 · 许可';
      flavor = '放手吧——不用碰，让啵啵贝带你到最后一刻……';
      rewardLabel = '许可方式';
      rewardValue = '放手高潮';
      rewardNote = '许可已生效 · 最终许可率 ' + rate + '%';
    } else {
      kicker = '时间到 · 放手高潮 · 憋着';
      flavor = '这次没抽中……放手的事，下次再说。';
      rewardLabel = '结算结果';
      rewardValue = '憋着';
      rewardNote = '未获得许可 · 最终许可率 ' + rate + '%';
    }
  } else if (ending === 'continuous') {
    /* 5. 连续（不限次数）：每轮必定许可，按轮次结算 */
    kicker = '连续模式 · 第 ' + S.round + ' 轮 · 许可';
    flavor = '第 ' + S.round + ' 轮完成。做得很好——还可以继续，不限次数。';
    rewardLabel = '连续结算';
    rewardValue = '第 ' + S.round + ' 轮';
    rewardNote = '连续许可 · 最终许可率 ' + rate + '%';
  } else if (ending === 'extension') {
    /* 6. 延长战：首轮抽签；失败可加时 3 分钟再抽一次 */
    if (allowed) {
      if (S.extended) {
        kicker = '延长战 · 许可';
        flavor = '延长战没有白费——你等到了许可。做得很好，现在不用忍了……';
        rewardLabel = '延长战结算';
        rewardValue = '可以了';
        rewardNote = '加时 3 分钟 · 最终许可率 ' + rate + '%';
      } else {
        kicker = '时间到 · 延长战 · 许可';
        flavor = '一次就抽中了许可——做得很好，现在不用忍了……';
        rewardLabel = '许可奖励';
        rewardValue = '可以了';
        rewardNote = '许可已生效 · 最终许可率 ' + rate + '%';
      }
    } else if (S.extended) {
      kicker = '延长战结束 · 憋着';
      flavor = '延长战也结束了，这次还是憋着。忍住了也算数，下次再来。';
      rewardLabel = '延长战结算';
      rewardValue = '憋着';
      rewardNote = '未中签 · 最终许可率 ' + rate + '%';
    } else {
      kicker = '时间到 · 延长战 · 憋着';
      flavor = '这次抽签是憋着……不过还有延长战：再加 3 分钟，忍住次数保留。';
      rewardLabel = '延长战机会';
      rewardValue = '+3 分钟';
      rewardNote = '未中签 · 可加时再抽一次';
      rewardResult = 'extend';
    }
  }

  els.resKicker.textContent = kicker;
  els.resTitle.dataset.result = allowed ? 'allow' : 'deny';
  els.resTitle.textContent = title;
  els.resFlavor.textContent = flavor;

  /* 奖励 / 结算卡：六种收尾都显示 */
  els.rewardBox.classList.remove('hidden');
  els.rewardBox.dataset.result = rewardResult;
  els.rewardLabel.textContent = rewardLabel;
  els.rewardValue.textContent = rewardValue;
  els.rewardNote.textContent = rewardNote;

  els.resTime.textContent = formatTime(S.totalSec);
  els.resEdges.textContent = String(S.edges);
  els.resRate.textContent = rate + '%';

  els.extendBtn.classList.toggle('hidden', !canExtend);
  els.againBtn.classList.toggle('hidden', !canAgain);
  if (canAgain) {
    const sub = els.againBtn.querySelector('small');
    if (sub) sub.textContent = '连续模式 · 进入第 ' + (S.round + 1) + ' 轮';
  }

  /* 非抽选的「许可」结算直接撒彩带（抽选的彩带已在滚轮落定时撒过） */
  if (!isLottery && allowed) launchConfetti();

  /* 允许结算（抽选抽中「可以了」/ 一定允许 / 放手高潮许可 / 连续每轮 / 延长战许可）→ 开始结算输出 */
  if (allowed) startSettlement();
  else if (els.resultSettlement) els.resultSettlement.classList.add('hidden');
}

/* 抽选动画：滚轮快速滚动 → 减速 → 落定 → 彩带/结算奖励 */
function launchConfetti() {
  const wrap = els.confetti;
  wrap.innerHTML = '';
  const colors = ['#ffffff', '#ffe6a7', '#ffd0dd', '#ff7c9f', '#ff5c8d', '#ffe9a8', '#ffb3c9', '#fff3d1'];
  for (let i = 0; i < 64; i++) {
    const p = document.createElement('i');
    p.style.left = (5 + Math.random() * 90) + 'vw';
    p.style.background = colors[Math.floor(Math.random() * colors.length)];
    p.style.width = (6 + Math.random() * 6) + 'px';
    p.style.height = (10 + Math.random() * 9) + 'px';
    p.style.borderRadius = Math.random() < 0.35 ? '50%' : '2px';
    p.style.animationDelay = (Math.random() * 0.45) + 's';
    p.style.animationDuration = (2.8 + Math.random() * 1.6) + 's';
    p.style.setProperty('--dx', ((Math.random() * 2 - 1) * 170).toFixed(0) + 'px');
    p.style.setProperty('--rot', ((Math.random() * 2 - 1) * 720).toFixed(0) + 'deg');
    wrap.appendChild(p);
  }
  clearTimeout(S.confettiTimer);
  S.confettiTimer = setTimeout(() => { wrap.innerHTML = ''; }, 6000);
}

function playLottery(allowed, rate, handsFree) {
  showView('result');

  /* 抽选进行中：只展示抽取机器，详情与按钮先隐藏 */
  els.resKicker.textContent = '时间到 · 抽选中……';
  els.resTitle.classList.add('hidden');
  els.resFlavor.classList.add('hidden');
  els.resultStats.classList.add('hidden');
  els.rewardBox.classList.add('hidden');
  els.extendBtn.classList.add('hidden');
  els.againBtn.classList.add('hidden');
  els.backStartBtn.classList.add('hidden');

  els.drawStage.classList.remove('hidden');
  els.drawStage.dataset.draw = 'drawing';
  els.drawMachine.classList.remove('win', 'lose');
  els.drawTag.textContent = '抽选中';
  els.drawCaption.textContent = '正在为你抽取……';
  els.drawReel.textContent = '？';
  els.drawReel.classList.remove('tick');

  const phrases = ['？', '可以了', '憋着', '许可', '再忍忍'];
  const delays = [
    ...Array(14).fill(60),
    ...Array(4).fill(100),
    ...Array(3).fill(160),
    ...Array(3).fill(240),
    ...Array(2).fill(340),
    480,
  ];
  const offset = randInt(0, phrases.length - 1);
  let i = 0;

  const tickReel = () => {
    els.drawReel.textContent = i === delays.length - 1 ? '？' : phrases[(i + offset) % phrases.length];
    els.drawReel.classList.remove('tick');
    void els.drawReel.offsetWidth;
    els.drawReel.classList.add('tick');
    const wait = delays[i];
    i++;
    if (i < delays.length) {
      S.drawTimer = setTimeout(tickReel, wait);
    } else {
      S.drawTimer = setTimeout(revealReel, wait);
    }
  };

  const revealReel = () => {
    const win = !!allowed;
    els.drawReel.textContent = win ? '可以了' : '憋着';
    els.drawReel.classList.remove('tick');
    void els.drawReel.offsetWidth;
    els.drawReel.classList.add('tick');
    els.drawMachine.classList.add(win ? 'win' : 'lose');
    els.drawStage.dataset.draw = win ? 'win' : 'lose';
    els.drawTag.textContent = win ? '中签' : '未中签';
    els.drawCaption.textContent = win ? '抽中了！' : '没抽中……';
    if (win) launchConfetti();
    S.revealTimer = setTimeout(() => {
      settleResult(allowed, rate, handsFree, true);
    }, 950);
  };

  tickReel();
}

function endGame() {
  if (!S.running) return;
  S.running = false;
  S.mode = 'ended';
  S.toyOutput = { suction:0, vibration:0, electric:0 };
  emitToyOutput();
  clearTimers();

  const rate = allowedRate();
  let allowed;
  if (S.ending === 'allow' || S.ending === 'continuous') allowed = true;
  else if (S.ending === 'deny') allowed = false;
  else allowed = Math.random() * 100 < rate; // 抽选 / 放手高潮 / 延长战

  reportEdgeingStats({ edges: S.edges | 0, ending: S.ending || '', round: S.round | 0, allowed: allowed, interrupted: false });

  const handsFree = S.ending === 'handsfree';

  if (S.ending === 'lottery') {
    playLottery(allowed, rate, handsFree);
  } else {
    settleResult(allowed, rate, handsFree, false);
    showView('result');
  }
}

function backToStart() {
  S.running = false;
  S.mode = 'ended';
  S.toyOutput = { suction:0, vibration:0, electric:0 };
  emitToyOutput();
  requestEdgeingStop();
  clearTimers();
  showView('start');
}

/* 紧急停止：立刻停掉计时 / 节拍 / 抽选动画 / 彩带 / 声音，清空本局状态并返回主页 */
function emergencyStop() {
  reportEdgeingStats({ edges: S.edges | 0, ending: S.ending || '', round: S.round | 0, interrupted: true });
  S.running = false;
  S.mode = 'ended';
  S.round = 1;
  S.extended = false;
  S.edges = 0;
  S.auto = null;
  S.manualKind = '';
  S.manualBpm = 100;
  S.toyOutput = { suction:0, vibration:0, electric:0 };
  emitToyOutput();
  requestEdgeingStop();

  /* 停掉所有计时器（游戏计时、节拍器、节拍重启、抽选滚动、抽选落定、彩带清理）与彩带 */
  clearTimers();

  /* 立刻静音：挂起 Web Audio，下一次开始时会自动 resume */
  if (actx) { try { actx.suspend(); } catch (e) {} }

  /* 清掉残留提示与抽选/结算元素 */
  clearTimeout(toastTimer);
  if (els.toast) els.toast.classList.remove('show');
  if (els.drawStage) els.drawStage.classList.add('hidden');
  if (els.drawMachine) els.drawMachine.classList.remove('win', 'lose');
  if (els.rewardBox) els.rewardBox.classList.add('hidden');

  showView('start');
  updateStartSummary();
}

/* ---------------- 开始页设置 ---------------- */
function markSelected(container, attr, value) {
  $$('.chip', container).forEach(c => c.classList.toggle('selected', String(c.dataset[attr]) === String(value)));
}

function updateStartSummary() {
  const d = DIFF[S.difficulty];
  els.difficultyHint.textContent =
    '快速' + Math.round(d.fast * 100) + '% · 慢速' + Math.round(d.slow * 100) +
    '% ｜ 基础许可率' + d.allow + '% · 「我快到了」+5%/次（上限+20%）';
  els.endingHint.textContent = ENDINGS[S.ending].hint;
}

/* ---------------- 自选 / 编辑指示词弹窗 ---------------- */
const WORD_GROUP_LABELS = { fast: '快速', slow: '慢速' };

function updateWordSummary() {
  const pool = enabledPool();
  const total = enabledTotal(pool);
  const all = totalWordCount();
  els.wordPickerSummary.textContent = '已选 ' + total + ' / ' + all;
  els.wordCount.textContent = '已选 ' + total + ' / ' + all;
  WORD_TYPES.forEach(t => {
    const node = $('.wg-count[data-count="' + t + '"]', els.wordGroups);
    if (node) node.textContent = pool[t].length + ' / ' + WORDS[t].length;
  });
}

function ensureWordIntensity() {
  WORD_TYPES.forEach(type => {
    WORDS[type].forEach(w => {
      const key = type + ':' + w.id;
      if (!S.wordIntensity[key]) S.wordIntensity[key] = { ...WORD_INTENSITY_DEFAULTS[type] };
    });
  });
}
function getWordIntensity(type, id) {
  const key = type + ':' + id;
  if (!S.wordIntensity[key]) S.wordIntensity[key] = { ...WORD_INTENSITY_DEFAULTS[type] };
  return S.wordIntensity[key];
}
function resetWordIntensity() {
  S.wordIntensity = {};
  ensureWordIntensity();
}

/* 新增一条自定义指示词（可编辑主句/副文案、调强度；右上角 × 可删除） */
function addCustomWord(type) {
  if (!WORD_TYPES.includes(type)) return;
  const id = 'custom-' + (++customWordSeq);
  WORDS[type].push({ id, word: '新指示词', flavor: '点这里填写副文案', bpm: WORD_DEFAULT_BPM[type], custom: true });
  S.wordIntensity[type + ':' + id] = { ...WORD_INTENSITY_DEFAULTS[type] };
  buildWordGroups();
  const input = els.wordGroups.querySelector('.word-row[data-key="' + type + ':' + id + '"] .wr-word-input');
  if (input) { input.focus(); input.select(); }
}

function deleteWord(type, id) {
  const arr = WORDS[type];
  const idx = arr.findIndex(w => w.id === id);
  if (idx < 0 || !arr[idx].custom) return;
  if (totalWordCount() <= 1) { toast('至少保留 1 条指示词'); return; }
  arr.splice(idx, 1);
  S.disabledWords.delete(type + ':' + id);
  delete S.wordIntensity[type + ':' + id];
  buildWordGroups();
  toast('已删除自定义指示词');
}

/* 一条指示词一行：开关 + 可编辑主句/副文案 + 三通道强度滑杆 + 删除自定义按钮 */
function buildWordGroups() {
  ensureWordIntensity();
  els.wordGroups.innerHTML = '';
  WORD_TYPES.forEach(type => {
    const group = document.createElement('div');
    group.className = 'word-group';

    const head = document.createElement('div');
    head.className = 'word-group-head';
    const title = document.createElement('span');
    title.className = 'wg-title';
    title.textContent = WORD_GROUP_LABELS[type];
    const count = document.createElement('span');
    count.className = 'wg-count';
    count.dataset.count = type;
    head.appendChild(title);
    head.appendChild(count);

    const rows = document.createElement('div');
    rows.className = 'word-rows';

    WORDS[type].forEach(w => {
      const key = type + ':' + w.id;
      const on = !S.disabledWords.has(key);
      const inten = getWordIntensity(type, w.id);

      const row = document.createElement('div');
      row.className = 'word-row' + (on ? '' : ' off');
      row.dataset.key = key;
      row.dataset.custom = w.custom ? '1' : '0';

      /* 启用 / 关闭 */
      const toggle = document.createElement('button');
      toggle.type = 'button';
      toggle.className = 'wr-toggle';
      toggle.textContent = '✓';
      toggle.setAttribute('aria-pressed', on ? 'true' : 'false');
      toggle.setAttribute('aria-label', (on ? '关闭' : '开启') + '指示词：' + w.word);
      toggle.title = on ? '点击关闭这条指示词' : '点击启用这条指示词';
      toggle.addEventListener('click', () => toggleWord(type, w.id));

      /* 可编辑内容：主句输入框 + 类型标签 + 副文案输入框（实时写回 WORDS） */
      const text = document.createElement('div');
      text.className = 'wr-text';
      const headLine = document.createElement('div');
      headLine.className = 'wr-head';

      const wordInput = document.createElement('input');
      wordInput.type = 'text';
      wordInput.className = 'wr-word-input';
      wordInput.value = w.word;
      wordInput.maxLength = 20;
      wordInput.placeholder = '主句';
      wordInput.setAttribute('aria-label', '指示词主句');
      wordInput.addEventListener('input', () => {
        w.word = wordInput.value;
        toggle.setAttribute('aria-label', (on ? '关闭' : '开启') + '指示词：' + (w.word || ''));
      });
      wordInput.addEventListener('blur', () => {
        const v = wordInput.value.trim();
        w.word = v || '新指示词';
        wordInput.value = w.word;
      });

      const typeEl = document.createElement('span');
      typeEl.className = 'wr-type';
      typeEl.textContent = WORD_GROUP_LABELS[type];

      /* 节拍频率：− [数字] ＋ 拍/分（60–150），直接写回 w.bpm；游戏中轮到这条指示时就按这个 BPM 走 */
      const bpmWrap = document.createElement('div');
      bpmWrap.className = 'wr-bpm';
      bpmWrap.title = '这条指示词的节拍频率（60–150 拍/分）';
      const bpmMinus = document.createElement('button');
      bpmMinus.type = 'button';
      bpmMinus.className = 'wr-bpm-step';
      bpmMinus.textContent = '−';
      bpmMinus.setAttribute('aria-label', '降低节拍频率');
      const bpmInput = document.createElement('input');
      bpmInput.type = 'number';
      bpmInput.className = 'wr-bpm-input';
      bpmInput.min = String(MIN_BPM);
      bpmInput.max = String(MAX_BPM);
      bpmInput.step = '1';
      bpmInput.value = String(wordBpmOf(type, w));
      bpmInput.setAttribute('aria-label', '节拍频率（拍/分）');
      const bpmPlus = document.createElement('button');
      bpmPlus.type = 'button';
      bpmPlus.className = 'wr-bpm-step';
      bpmPlus.textContent = '＋';
      bpmPlus.setAttribute('aria-label', '提高节拍频率');
      const bpmUnit = document.createElement('span');
      bpmUnit.className = 'wr-bpm-unit';
      bpmUnit.textContent = '拍/分';

      const currentBpm = () => {
        const cur = Number.isFinite(+w.bpm) && +w.bpm > 0 ? Math.round(+w.bpm) : WORD_DEFAULT_BPM[type];
        return clamp(cur, MIN_BPM, MAX_BPM);
      };
      const syncBpm = raw => {
        const s = String(raw == null ? '' : raw).trim();
        const n = s === '' ? NaN : Number(s);
        const v = clamp(Number.isFinite(n) ? Math.round(n) : currentBpm(), MIN_BPM, MAX_BPM);
        w.bpm = v;
        bpmInput.value = String(v);
        return v;
      };
      bpmInput.addEventListener('input', () => {
        const n = Math.round(+bpmInput.value);
        if (Number.isFinite(n) && n >= MIN_BPM && n <= MAX_BPM) w.bpm = n;
      });
      bpmInput.addEventListener('blur', () => syncBpm(bpmInput.value));
      bpmInput.addEventListener('change', () => syncBpm(bpmInput.value));
      bpmMinus.addEventListener('click', () => {
        const cur = Number.isFinite(+bpmInput.value) ? Math.round(+bpmInput.value) : currentBpm();
        syncBpm(cur - 1);
      });
      bpmPlus.addEventListener('click', () => {
        const cur = Number.isFinite(+bpmInput.value) ? Math.round(+bpmInput.value) : currentBpm();
        syncBpm(cur + 1);
      });
      bpmWrap.appendChild(bpmMinus);
      bpmWrap.appendChild(bpmInput);
      bpmWrap.appendChild(bpmPlus);
      bpmWrap.appendChild(bpmUnit);

      const flavorInput = document.createElement('input');
      flavorInput.type = 'text';
      flavorInput.className = 'wr-flavor-input';
      flavorInput.value = w.flavor;
      flavorInput.maxLength = 80;
      flavorInput.placeholder = '副文案（可留空）';
      flavorInput.setAttribute('aria-label', '指示词副文案');
      flavorInput.addEventListener('input', () => { w.flavor = flavorInput.value; });
      flavorInput.addEventListener('blur', () => {
        w.flavor = flavorInput.value.trim();
        flavorInput.value = w.flavor;
      });

      headLine.appendChild(wordInput);
      headLine.appendChild(typeEl);
      headLine.appendChild(bpmWrap);
      text.appendChild(headLine);
      text.appendChild(flavorInput);

      /* 三通道强度滑杆：吮吸 / 震动 / 电击，各自 0–100 */
      const sliders = document.createElement('div');
      sliders.className = 'wr-sliders';
      WORD_CHANNELS.forEach(ch => {
        const cell = document.createElement('div');
        cell.className = 'wr-slider ' + ch.key;

        const top = document.createElement('div');
        top.className = 'wr-sl-head';
        const labelEl = document.createElement('span');
        labelEl.className = 'wr-sl-label';
        labelEl.textContent = ch.label;
        const valEl = document.createElement('b');
        valEl.className = 'wr-sl-val';
        valEl.textContent = String(inten[ch.key]);
        top.appendChild(labelEl);
        top.appendChild(valEl);

        const range = document.createElement('input');
        range.type = 'range';
        range.className = 'wr-range';
        range.min = '0';
        range.max = '100';
        range.step = '1';
        range.value = String(inten[ch.key]);
        range.setAttribute('aria-label', w.word + ' 的' + ch.label + '强度');
        range.style.setProperty('--p', inten[ch.key] + '%');
        range.addEventListener('input', () => {
          const v = clamp(Math.round(+range.value || 0), 0, 100);
          inten[ch.key] = v;
          valEl.textContent = String(v);
          range.style.setProperty('--p', v + '%');
        });

        cell.appendChild(top);
        cell.appendChild(range);
        sliders.appendChild(cell);
      });

      /* 自定义词：可删除；内置词占位隐藏，保持列对齐 */
      const del = document.createElement('button');
      del.type = 'button';
      del.className = 'wr-del' + (w.custom ? '' : ' placeholder');
      del.textContent = '×';
      if (w.custom) {
        del.title = '删除这条自定义指示词';
        del.setAttribute('aria-label', '删除自定义指示词：' + w.word);
        del.addEventListener('click', () => deleteWord(type, w.id));
      } else {
        del.tabIndex = -1;
        del.setAttribute('aria-hidden', 'true');
      }

      row.appendChild(toggle);
      row.appendChild(text);
      row.appendChild(sliders);
      row.appendChild(del);
      rows.appendChild(row);
    });

    const addBtn = document.createElement('button');
    addBtn.type = 'button';
    addBtn.className = 'add-word-btn';
    addBtn.dataset.add = type;
    addBtn.textContent = '＋ 新增' + WORD_GROUP_LABELS[type] + '指示词';
    addBtn.addEventListener('click', () => addCustomWord(type));

    group.appendChild(head);
    group.appendChild(rows);
    group.appendChild(addBtn);
    els.wordGroups.appendChild(group);
  });
  updateWordSummary();
}

function toggleWord(type, id) {
  const key = type + ':' + id;
  if (S.disabledWords.has(key)) {
    S.disabledWords.delete(key);
  } else {
    if (enabledTotal() <= 1) { toast('至少保留 1 条指示词'); return; }
    S.disabledWords.add(key);
  }
  buildWordGroups();
}

function openWordModal() {
  buildWordGroups();
  els.wordModal.classList.remove('hidden');
  const groups = document.getElementById('wordGroups');
  if (groups) groups.scrollTop = 0;
  const b = edgeingBridge();
  if (b && typeof b.scrollToTop === 'function') {
    try { b.scrollToTop(); } catch (e) {}
  }
}
function closeWordModal() { els.wordModal.classList.add('hidden'); }

/* ---------------- 第四声「哒」试听 / 选择 ---------------- */
function buildDaList() {
  els.daList.innerHTML = '';
  const letters = 'ABCDE';
  DA_VARIANTS.forEach((v, idx) => {
    const on = S.daVariant === v.id;
    const b = document.createElement('button');
    b.type = 'button';
    b.className = 'da-option' + (on ? ' selected' : '');
    b.dataset.da = v.id;
    b.setAttribute('aria-pressed', on ? 'true' : 'false');

    const badge = document.createElement('span');
    badge.className = 'da-badge';
    badge.textContent = letters[idx] || String(idx + 1);
    const info = document.createElement('span');
    info.className = 'da-info';
    const name = document.createElement('span');
    name.className = 'da-name';
    name.textContent = v.name;
    const desc = document.createElement('span');
    desc.className = 'da-desc';
    desc.textContent = v.desc;
    info.appendChild(name);
    info.appendChild(desc);
    const state = document.createElement('span');
    state.className = 'da-state';
    state.textContent = on ? '✓ 已选' : '▶ 试听';
    b.appendChild(badge);
    b.appendChild(info);
    b.appendChild(state);

    b.addEventListener('click', () => {
      S.daVariant = v.id;
      buildDaList();
      previewDa(v.id);
    });
    els.daList.appendChild(b);
  });
  const cur = DA_VARIANTS.find(v => v.id === S.daVariant) || DA_VARIANTS[0];
  els.daCurrent.textContent = '当前：' + cur.name;
}

/* 立刻试听一次所选的「哒」 */
function previewDa(id) {
  initAudio();
  try {
    if (!actx) return;
    playDa(actx.currentTime + 0.03, id);
  } catch (e) {}
}

/* 以 120 BPM 试听完整一小节：咚 · 咚 · 咚 · 哒 */
function auditionBar() {
  initAudio();
  try {
    if (!actx) return;
    const t = actx.currentTime + 0.04;
    const gap = 0.5;
    for (let i = 0; i < 3; i++) {
      const v = beatVoice(i);
      playDong(t + i * gap, v.gain);
    }
    playDa(t + 3 * gap);
  } catch (e) {}
}

function openBeatModal() { initAudio(); buildDaList(); els.beatModal.classList.remove('hidden'); }
function closeBeatModal() { els.beatModal.classList.add('hidden'); }

/* ---------------- 初始化 ---------------- */
/* Android WebView 嵌套在原生 ScrollView 里时，内部 overflow 容器的原生惯性滚动可能不响应；
   这里为开始页、指示词列表、第四声列表、结算页加一层触摸拖动滚动（仅纵向），
   避开 range 滑杆（横向拖动仍由原生 range 处理）。 */
function enableInnerTouchScroll(el) {
  if (!el || el.dataset.touchScrollBound) return;
  el.dataset.touchScrollBound = '1';
  let startY = 0, startTop = 0, dragging = false, lastY = 0, lastT = 0, velocity = 0, momentumFrame = 0;
  const stopMomentum = () => { if (momentumFrame) { cancelAnimationFrame(momentumFrame); momentumFrame = 0; } };
  el.addEventListener('touchstart', e => {
    if (e.touches.length !== 1) return;
    const t = e.target;
    if (t && t.closest && t.closest('input[type="range"]')) return;
    stopMomentum();
    dragging = true;
    startY = lastY = e.touches[0].clientY;
    startTop = el.scrollTop;
    lastT = performance.now();
    velocity = 0;
  }, { passive: true });
  el.addEventListener('touchmove', e => {
    if (!dragging) return;
    const y = e.touches[0].clientY;
    const dy = y - startY;
    const now = performance.now();
    if (Math.abs(dy) > 3) {
      if (e.cancelable) e.preventDefault();
      const max = Math.max(0, el.scrollHeight - el.clientHeight);
      el.scrollTop = Math.max(0, Math.min(max, startTop - dy));
      const dt = Math.max(1, now - lastT);
      velocity = (lastY - y) / dt;
      lastY = y;
      lastT = now;
    }
  }, { passive: false });
  const endDrag = () => {
    if (!dragging) return;
    dragging = false;
    let v = velocity;
    const step = () => {
      if (Math.abs(v) < 0.02) { momentumFrame = 0; return; }
      const max = Math.max(0, el.scrollHeight - el.clientHeight);
      const next = Math.max(0, Math.min(max, el.scrollTop + v * 16));
      if (next === el.scrollTop) { momentumFrame = 0; return; }
      el.scrollTop = next;
      v *= 0.94;
      momentumFrame = requestAnimationFrame(step);
    };
    step();
  };
  el.addEventListener('touchend', endDrag, { passive: true });
  el.addEventListener('touchcancel', () => { dragging = false; stopMomentum(); }, { passive: true });
}

function init() {
  els = {
    startView: $('#view-start'),
    gameView: $('#view-game'),
    resultView: $('#view-result'),
    durChips: $('#durChips'),
    customMinRow: $('#customMinRow'),
    customMin: $('#customMin'),
    difficultyChips: $('#difficultyChips'),
    difficultyHint: $('#difficultyHint'),
    endingChips: $('#endingChips'),
    endingHint: $('#endingHint'),
    openWordModal: $('#openWordModal'),
    wordPickerSummary: $('#wordPickerSummary'),
    openSettlementModal: $('#openSettlementModal'),
    settlementSummary: $('#settlementSummary'),
    settlementModal: $('#settlementModal'),
    settlementModalBackdrop: $('#settlementModalBackdrop'),
    settlementModalClose: $('#settlementModalClose'),
    settlementList: $('#settlementList'),
    settlementReset: $('#settlementReset'),
    settlementDone: $('#settlementDone'),
    wordModal: $('#wordModal'),
    wordModalBackdrop: $('#wordModalBackdrop'),
    wordModalClose: $('#wordModalClose'),
    wordGroups: $('#wordGroups'),
    wordSelectAll: $('#wordSelectAll'),
    wordRestore: $('#wordRestore'),
    wordCount: $('#wordCount'),
    wordDone: $('#wordDone'),
    openBeatModal: $('#openBeatModal'),
    beatModal: $('#beatModal'),
    beatModalBackdrop: $('#beatModalBackdrop'),
    beatModalClose: $('#beatModalClose'),
    daList: $('#daList'),
    daCurrent: $('#daCurrent'),
    daAuditionBar: $('#daAuditionBar'),
    beatDone: $('#beatDone'),
    startBtn: $('#startBtn'),
    timeLeft: $('#timeLeft'),
    timeDot: $('#timeDot'),
    modePill: $('#modePill'),
    modeText: $('#modeText'),
    ghostWord: $('#ghostWord'),
    bigWord: $('#bigWord'),
    beatBars: $('#beatBars'),
    metaLine: $('#metaLine'),
    flavorLine: $('#flavorLine'),
    edgesLine: $('#edgesLine'),
    btnContinue: $('#btnContinue'),
    btnSlower: $('#btnSlower'),
    btnStop: $('#btnStop'),
    hintLine: $('#hintLine'),
    bpmSlider: $('#bpmSlider'),
    bpmVal: $('#bpmVal'),
    btnSprint: $('#btnSprint'),
    btnEdge: $('#btnEdge'),
    edgeLabel: $('#edgeLabel'),
    resKicker: $('#resKicker'),
    resTitle: $('#resTitle'),
    resFlavor: $('#resFlavor'),
    resTime: $('#resTime'),
    resEdges: $('#resEdges'),
    resRate: $('#resRate'),
    resultStats: $('#resultStats'),
    resultSettlement: $('#resultSettlement'),
    resultSettlementTitle: $('#resultSettlementTitle'),
    resultSettlementTimers: $('#resultSettlementTimers'),
    drawStage: $('#drawStage'),
    drawMachine: $('#drawMachine'),
    drawTag: $('#drawTag'),
    drawReel: $('#drawReel'),
    drawCaption: $('#drawCaption'),
    rewardBox: $('#rewardBox'),
    rewardLabel: $('#rewardLabel'),
    rewardNote: $('#rewardNote'),
    rewardValue: $('#rewardValue'),
    confetti: $('#confetti'),
    extendBtn: $('#extendBtn'),
    againBtn: $('#againBtn'),
    backStartBtn: $('#backStartBtn'),
    btnEmergency: $('#btnEmergency'),
    toast: $('#toast'),
  };

  /* 时间：固定 / 自己决定 / 随机 */
  els.durChips.addEventListener('click', e => {
    const b = e.target.closest('.chip');
    if (!b) return;
    const v = b.dataset.min;
    if (v === 'random') S.durationMode = 'random';
    else if (v === 'custom') S.durationMode = 'custom';
    else { S.durationMode = 'fixed'; S.durationMin = +v || 10; }
    markSelected(els.durChips, 'min', v);
    els.customMinRow.classList.toggle('hidden', S.durationMode !== 'custom');
  });
  els.customMin.addEventListener('change', e => {
    S.customMin = clamp(Math.round(+e.target.value || 12), 1, 120);
    e.target.value = String(S.customMin);
  });

  /* 难度 */
  els.difficultyChips.addEventListener('click', e => {
    const b = e.target.closest('.chip');
    if (!b) return;
    S.difficulty = b.dataset.diff;
    markSelected(els.difficultyChips, 'diff', S.difficulty);
    updateStartSummary();
  });

  /* 最后 */
  els.endingChips.addEventListener('click', e => {
    const b = e.target.closest('.chip');
    if (!b) return;
    S.ending = b.dataset.ending;
    markSelected(els.endingChips, 'ending', S.ending);
    updateStartSummary();
  });

  updateStartSummary();

  /* 自选指示词 */
  buildWordGroups();
  els.openWordModal.addEventListener('click', openWordModal);
  els.wordModalClose.addEventListener('click', closeWordModal);
  els.wordModalBackdrop.addEventListener('click', closeWordModal);
  els.wordDone.addEventListener('click', closeWordModal);
  els.wordSelectAll.addEventListener('click', () => { S.disabledWords.clear(); buildWordGroups(); });
  els.wordRestore.addEventListener('click', () => {
    /* 重置强度：当前所有指示词（含自定义）的吮吸 / 震动 / 电击恢复为类型默认值；不改文案、启用状态和自定义词 */
    resetWordIntensity();
    buildWordGroups();
  });

  /* 结算强度：三通道各自设置强度 0–100 与持续时间 0–120 秒 */
  renderSettlementUi();
  els.openSettlementModal.addEventListener('click', openSettlementModal);
  els.settlementModalClose.addEventListener('click', closeSettlementModal);
  els.settlementModalBackdrop.addEventListener('click', closeSettlementModal);
  els.settlementDone.addEventListener('click', closeSettlementModal);
  els.settlementReset.addEventListener('click', () => {
    S.settlement = JSON.parse(JSON.stringify(SETTLEMENT_DEFAULTS));
    renderSettlementUi();
  });
  SETTLEMENT_CHANNELS.forEach(({ key, cap }) => {
    const sEl = document.getElementById('settle' + cap + 'Strength');
    const dEl = document.getElementById('settle' + cap + 'Duration');
    if (sEl) sEl.addEventListener('input', () => {
      S.settlement[key].strength = clamp(Math.round(+sEl.value || 0), 0, 100);
      renderSettlementUi();
    });
    if (dEl) dEl.addEventListener('input', () => {
      S.settlement[key].duration = clamp(Math.round(+dEl.value || 0), 0, 120);
      renderSettlementUi();
    });
  });
  document.addEventListener('keydown', e => {
    if (e.key !== 'Escape') return;
    if (!els.wordModal.classList.contains('hidden')) closeWordModal();
    if (!els.settlementModal.classList.contains('hidden')) closeSettlementModal();
    if (!els.beatModal.classList.contains('hidden')) closeBeatModal();
  });

  /* 第四声「哒」试听 / 选择 */
  els.openBeatModal.addEventListener('click', openBeatModal);
  els.beatModalBackdrop.addEventListener('click', closeBeatModal);
  els.beatModalClose.addEventListener('click', closeBeatModal);
  els.beatDone.addEventListener('click', closeBeatModal);
  els.daAuditionBar.addEventListener('click', auditionBar);

  /* 开始 / 再来一次 / 延长战 / 返回 */
  /* 紧急停止：任何时刻一击停止所有并回到主页 */
  els.btnEmergency.addEventListener('click', emergencyStop);

  els.startBtn.addEventListener('click', () => { initAudio(); S.round = 1; startGameFromSettings(); });
  els.againBtn.addEventListener('click', () => {
    initAudio();
    if (S.ending === 'continuous') S.round += 1;
    startGameFromSettings();
  });
  els.extendBtn.addEventListener('click', () => { initAudio(); startExtension(); });
  els.backStartBtn.addEventListener('click', backToStart);

  /* 继续：恢复原有自动控制 */
  els.btnContinue.addEventListener('click', resumeAuto);

  /* 慢一点：手动降速 10 拍/分 */
  els.btnSlower.addEventListener('click', slower);

  /* 停：切到停模式（不计数） */
  els.btnStop.addEventListener('click', () => enterStop(false));

  /* 我快到了：切到停模式并计数；停模式下按钮变成「我忍住了」，再点回到正常模式（自动控制） */
  els.btnEdge.addEventListener('click', () => {
    if (S.mode === 'stop') resumeAuto();
    else enterStop(true);
  });

  /* 冲刺：手动切到最高速 */
  els.btnSprint.addEventListener('click', sprint);

  /* 顶部状态胶囊：点击也回到自动控制 */
  els.modePill.addEventListener('click', resumeAuto);

  /* 速度滑杆：拖动即进入手动模式 */
  els.bpmSlider.addEventListener('input', () => {
    if (!S.running) return;
    const v = clamp(+els.bpmSlider.value || 100, MIN_BPM, MAX_BPM);
    S.mode = 'manual';
    S.manualKind = 'slider';
    S.manualBpm = v;
    setWord('自己来', '节奏由你来定，别越过那条线……', speedLabelFor(v));
    render();
    scheduleBeats();
  });

  /* 切到后台：停节拍并暂停计时；回来继续 */
  document.addEventListener('visibilitychange', () => {
    if (document.hidden) {
      /* 切后台/锁屏：立刻归零寸止输出，节拍与计时暂停；回来后再恢复 */
      S.toyOutput = { suction:0, vibration:0, electric:0 };
      emitToyOutput();
      cancelSettlement();
      clearTimeout(S.toyPulseTimer); S.toyPulseTimer = null;
      clearInterval(S.beatTimer); S.beatTimer = null;
      clearInterval(S.timer); S.timer = null;
    } else if (S.running) {
      S.lastTs = performance.now();
      if (!S.timer) S.timer = setInterval(tick, 100);
      render();
      restartBeats();
    }
  });

  /* 页面关闭/重载：尽力归零并通知原生收起寸止会话 */
  window.addEventListener('pagehide', () => {
    S.toyOutput = { suction:0, vibration:0, electric:0 };
    emitToyOutput();
    requestEdgeingStop();
  });
  window.BoboEdgeing = {
    forceStop: function () {
      try {
        emergencyStop();
        document.querySelectorAll('.view').forEach(v => { v.scrollTop = 0; });
        window.scrollTo(0, 0);
      } catch (e) {}
    }
  };

  enableInnerTouchScroll(document.getElementById('view-start'));
  enableInnerTouchScroll(document.getElementById('wordGroups'));
  enableInnerTouchScroll(document.getElementById('settlementList'));
  enableInnerTouchScroll(document.querySelector('#beatModal .da-list'));
  enableInnerTouchScroll(document.getElementById('view-result'));
  showView('start');
}

document.addEventListener('DOMContentLoaded', init);
