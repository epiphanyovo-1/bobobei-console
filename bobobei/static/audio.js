/**
 * audio.js — 音频频率驱动引擎（浏览器端 Web Audio API）
 *
 * 映射设计：
 *   低频 40–160 Hz    → 吮吸：慢起慢落的包络，低音越强吮吸越强
 *   中频 250–2000 Hz  → 震动：较快跟随中频能量（旋律 / 人声 / 鼓的中频）
 *   高频 3–10 kHz     → 电流：只在「高频能量突然上升」的瞬态触发短脉冲，带冷却与上限
 *
 * 所有输出都经过自适应底噪 / 峰值归一化，因此不同音量、不同音源都能获得可用行程；
 * 没有声音时自动回落到 0。分析全在本地完成，只把三路 0..100 的整数强度发给服务器。
 */

export const MOTORS = ['suction', 'vibration', 'electric'];

export const BANDS = {
  suction: { label: '低频', low: 40, high: 160, color: '#4fe3c1' },
  vibration: { label: '中频', low: 250, high: 2000, color: '#ffb45e' },
  electric: { label: '高频', low: 3000, high: 10000, color: '#c49bff' },
};

const TICK_MS = 70; // ≈14.3 Hz 发送/分析节奏
const clamp = (v, a, b) => Math.max(a, Math.min(b, v));

export class AudioError extends Error {
  constructor(message, cause) {
    super(message);
    this.name = 'AudioError';
    if (cause) this.cause = cause;
  }
}

export class AudioReactive {
  constructor({ onLevels = () => {}, onEnded = () => {} } = {}) {
    this.onLevels = onLevels;
    this.onEnded = onEnded;

    this.ctx = null;
    this.analyser = null;
    this.outGain = null;
    this.freq = null;
    this.binCount = 0;
    this.binHz = 0;

    this.running = false;
    this.sourceType = null;
    this.timer = null;
    this.rafId = null;
    this.lastTick = 0;

    this.mediaEl = null;
    this.mediaSourceNode = null;
    this.mediaObjectUrl = null;
    this.bufferSource = null;
    this.activeStream = null;
    this.activeNodes = [];
    this._audible = false;

    this.canvas = null;
    this.canvasCtx = null;

    this.caps = { suction: 100, vibration: 100, electric: 15 };
    this.config = {
      sensitivity: 1.0,
      volume: 65,
      max: { suction: 85, vibration: 70, electric: 10 },
      enabled: { suction: true, vibration: true, electric: false },
    };

    this._wakeLock = null;
    this._onVisibility = () => {
      if (document.visibilityState === 'visible' && this.running && !this._wakeLock) {
        this._requestWakeLock();
      }
    };
    document.addEventListener('visibilitychange', this._onVisibility);

    this._resetDsp();
    this.metrics = {
      db: { suction: -100, vibration: -100, electric: -100 },
      norms: { suction: 0, vibration: 0, electric: 0 },
      out: { suction: 0, vibration: 0, electric: 0 },
    };
  }

  // ================================================================ 配置
  setCaps(caps) {
    if (!caps) return;
    for (const m of MOTORS) {
      const raw = Number(caps[m]);
      if (Number.isFinite(raw)) this.caps[m] = clamp(Math.round(raw), 0, 100);
      this.config.max[m] = clamp(Number(this.config.max[m]) || 0, 0, this.caps[m]);
    }
  }

  setConfig(patch) {
    if (!patch) return;
    if (patch.sensitivity != null) {
      const v = Number(patch.sensitivity);
      if (Number.isFinite(v)) this.config.sensitivity = clamp(v, 0.2, 3);
    }
    if (patch.volume != null) {
      const v = Number(patch.volume);
      if (Number.isFinite(v)) {
        this.config.volume = clamp(Math.round(v), 0, 100);
        this._applyVolume();
      }
    }
    if (patch.max) {
      for (const m of MOTORS) {
        if (patch.max[m] != null) {
          const v = Number(patch.max[m]);
          if (Number.isFinite(v)) this.config.max[m] = clamp(Math.round(v), 0, this.caps[m]);
        }
      }
    }
    if (patch.enabled) {
      for (const m of MOTORS) {
        if (patch.enabled[m] != null) this.config.enabled[m] = !!patch.enabled[m];
      }
    }
  }

  _volumeGain() {
    return (this.config.volume / 100) * 0.9;
  }

  _applyVolume() {
    if (!this.ctx || !this.outGain) return;
    const now = this.ctx.currentTime;
    try {
      this.outGain.gain.cancelScheduledValues(now);
      this.outGain.gain.setTargetAtTime(this._volumeGain(), now, 0.02);
    } catch {
      this.outGain.gain.value = this._volumeGain();
    }
  }

  // ================================================================ 图形
  attachCanvas(canvas) {
    this.canvas = canvas;
    this.canvasCtx = canvas ? canvas.getContext('2d') : null;
    this.renderIdle();
  }

  renderIdle() {
    if (!this.running) this._drawFrame(0);
  }

  _startDraw() {
    if (this.rafId) cancelAnimationFrame(this.rafId);
    const loop = () => {
      if (!this.running) {
        this.rafId = null;
        return;
      }
      this._drawFrame(performance.now() / 1000);
      this.rafId = requestAnimationFrame(loop);
    };
    this.rafId = requestAnimationFrame(loop);
  }

  _stopDraw() {
    if (this.rafId) cancelAnimationFrame(this.rafId);
    this.rafId = null;
  }

  _drawFrame(timeSec) {
    const canvas = this.canvas;
    const ctx = this.canvasCtx;
    if (!canvas || !ctx) return;
    const rect = canvas.getBoundingClientRect();
    if (rect.width < 8 || rect.height < 8) return;
    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    const pixelW = Math.round(rect.width * dpr);
    const pixelH = Math.round(rect.height * dpr);
    if (canvas.width !== pixelW || canvas.height !== pixelH) {
      canvas.width = pixelW;
      canvas.height = pixelH;
    }
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    const W = rect.width;
    const H = rect.height;
    ctx.clearRect(0, 0, W, H);

    // 低对比网格
    ctx.save();
    ctx.strokeStyle = 'rgba(255,255,255,0.04)';
    ctx.lineWidth = 1;
    for (let g = 1; g <= 3; g += 1) {
      const y = Math.round((H * g) / 4) + 0.5;
      ctx.beginPath();
      ctx.moveTo(0, y);
      ctx.lineTo(W, y);
      ctx.stroke();
    }
    ctx.restore();

    const padBottom = 20;
    const padTop = 12;
    const usableH = H - padBottom - padTop;

    if (!this.running || !this.analyser) {
      // 空闲时的呼吸点阵
      const n = Math.max(28, Math.min(64, Math.floor(W / 10)));
      const gap = Math.max(2, W / n * 0.35);
      const bw = W / n - gap;
      for (let i = 0; i < n; i += 1) {
        const wave = 0.5 + 0.5 * Math.sin(i * 0.52 + timeSec * 1.3);
        const h = 3 + wave * 8;
        ctx.fillStyle = 'rgba(255,255,255,0.07)';
        this._roundRect(ctx, i * (bw + gap) + gap / 2, H - padBottom - h, bw, h, Math.min(2.5, bw / 2));
        ctx.fill();
      }
      ctx.fillStyle = 'rgba(255,255,255,0.05)';
      ctx.fillRect(0, H - padBottom, W, 1);
      return;
    }

    const n = this.binCount;
    const binHz = this.binHz;
    const bars = Math.max(42, Math.min(84, Math.floor(W / 8.5)));
    const fMin = 35;
    const fMax = 16000;
    const gap = Math.max(1.5, (W / bars) * 0.28);
    const bw = W / bars - gap;

    for (let i = 0; i < bars; i += 1) {
      const f0 = fMin * Math.pow(fMax / fMin, i / bars);
      const f1 = fMin * Math.pow(fMax / fMin, (i + 1) / bars);
      const b0 = Math.max(1, Math.floor(f0 / binHz));
      const b1 = Math.min(n - 1, Math.max(b0, Math.floor(f1 / binHz)));
      let sum = 0;
      let count = 0;
      for (let b = b0; b <= b1; b += 1) {
        let db = this.freq[b];
        if (!Number.isFinite(db)) db = -110;
        sum += Math.pow(10, db / 10);
        count += 1;
      }
      const db = 10 * Math.log10(sum / Math.max(1, count) + 1e-20);
      const fMid = Math.sqrt(f0 * f1);
      let v = clamp((db + 80) / 62, 0, 1);
      // 只作用于可视化：中高频能量通常远低于低频，适当提亮让三段都看得见
      if (fMid >= 2400) v = clamp(v * 1.9, 0, 1);
      else if (fMid >= 190) v = clamp(v * 1.2, 0, 1);
      v = Math.pow(v, 1.25);
      const barH = Math.max(2, v * usableH);
      const x = i * (W / bars) + gap / 2;
      const y = H - padBottom - barH;
      let color;
      if (fMid < 190) color = '79,227,193';
      else if (fMid < 2400) color = '255,180,94';
      else color = '196,155,255';
      const alpha = 0.3 + v * 0.68;
      ctx.save();
      if (v > 0.08) {
        ctx.shadowColor = `rgba(${color},${Math.min(0.7, v)})`;
        ctx.shadowBlur = 9;
      }
      ctx.fillStyle = `rgba(${color},${alpha})`;
      this._roundRect(ctx, x, y, Math.max(1.5, bw), barH, Math.min(3, Math.max(1.5, bw / 2)));
      ctx.fill();
      ctx.restore();
    }

    // 底线
    ctx.fillStyle = 'rgba(255,255,255,0.07)';
    ctx.fillRect(0, H - padBottom, W, 1);
  }

  _roundRect(ctx, x, y, w, h, r) {
    const rr = Math.max(0, Math.min(r, w / 2, h / 2));
    ctx.beginPath();
    ctx.moveTo(x + rr, y);
    ctx.arcTo(x + w, y, x + w, y + h, rr);
    ctx.arcTo(x + w, y + h, x, y + h, rr);
    ctx.arcTo(x, y + h, x, y, rr);
    ctx.arcTo(x, y, x + w, y, rr);
    ctx.closePath();
  }

  // ================================================================ 启动
  async start(type, opts = {}) {
    if (this.running) throw new AudioError('声控已经在运行');
    this.sourceType = type;
    await this._ensureContext();
    try {
      if (type === 'demo') {
        this._startDemo();
      } else if (type === 'file') {
        await this._startFile(opts.file, opts.audioEl);
      } else if (type === 'mic') {
        await this._startMic();
      } else if (type === 'system') {
        await this._startSystem();
      } else {
        throw new AudioError('未知音源类型');
      }
    } catch (err) {
      this._cleanupSource();
      throw this._asAudioError(err, type);
    }

    this._resetDsp();
    this.running = true;
    this.lastTick = performance.now();
    this.timer = setInterval(() => this._tick(), TICK_MS);
    this._requestWakeLock();
    this._startDraw();
  }

  async _ensureContext() {
    if (!this.ctx) {
      const AC = window.AudioContext || window.webkitAudioContext;
      if (!AC) throw new AudioError('当前浏览器不支持 Web Audio API，请换用新版 Chrome / Edge / Safari。');
      this.ctx = new AC({ latencyHint: 'interactive' });
      this.analyser = this.ctx.createAnalyser();
      // 2048 @ 48k ≈ 43ms 窗口：既能覆盖 40Hz 低频（约 5 个 bin），又能抓住踩镲这类短瞬态
      this.analyser.fftSize = 2048;
      this.analyser.smoothingTimeConstant = 0.0;
      this.analyser.minDecibels = -100;
      this.analyser.maxDecibels = 0;
      this.binCount = this.analyser.frequencyBinCount;
      this.binHz = this.ctx.sampleRate / this.analyser.fftSize;
      this.freq = new Float32Array(this.binCount);
      this.outGain = this.ctx.createGain();
      this.outGain.gain.value = 0;
      this.outGain.connect(this.ctx.destination);
      this._applyVolume();
    }
    if (this.ctx.state !== 'running') {
      try {
        await this.ctx.resume();
      } catch {
        // 某些浏览器需要等待用户手势；start() 本身由点击触发
      }
    }
  }

  _connectAudible() {
    this.analyser.connect(this.outGain);
    this._audible = true;
  }

  _startDemo() {
    const buffer = buildDemoBuffer(this.ctx);
    const src = this.ctx.createBufferSource();
    src.buffer = buffer;
    src.loop = true;
    src.connect(this.analyser);
    this._connectAudible();
    src.start();
    this.bufferSource = src;
  }

  async _startFile(file, audioEl) {
    if (!file) throw new AudioError('请先选择音频文件');
    if (!audioEl) throw new AudioError('缺少播放器元素');
    if (this.mediaEl && this.mediaEl !== audioEl) {
      // 理论上不会发生；保证同一元素只绑定一次 MediaElementSource
      this.mediaEl = null;
      this.mediaSourceNode = null;
    }
    if (!this.mediaEl) {
      this.mediaEl = audioEl;
      audioEl.loop = true;
      audioEl.playsInline = true;
      audioEl.preload = 'auto';
      try {
        this.mediaSourceNode = this.ctx.createMediaElementSource(audioEl);
      } catch (err) {
        this.mediaEl = null;
        throw new AudioError('无法接管音频播放器（MediaElementSource 创建失败）', err);
      }
    }
    if (this.mediaObjectUrl) {
      URL.revokeObjectURL(this.mediaObjectUrl);
      this.mediaObjectUrl = null;
    }
    this.mediaObjectUrl = URL.createObjectURL(file);
    audioEl.loop = true;
    audioEl.src = this.mediaObjectUrl;
    audioEl.load();
    this.mediaSourceNode.connect(this.analyser);
    this.activeNodes.push(this.mediaSourceNode);
    this._connectAudible();
    try {
      await audioEl.play();
    } catch (err) {
      const name = err && err.name;
      if (name === 'NotAllowedError') {
        throw new AudioError('浏览器阻止了自动播放，请再次点击「开启声控」重试。', err);
      }
      if (name === 'NotSupportedError') {
        throw new AudioError('浏览器无法解码这个音频文件，请换 MP3 / M4A / WAV。', err);
      }
      throw new AudioError(`音频播放失败：${(err && err.message) || err}`, err);
    }
  }

  async _startMic() {
    if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
      throw new AudioError('当前页面无法使用麦克风：请用 HTTPS 或 localhost 打开（手机通过局域网 IP 的 HTTP 访问会被浏览器禁用）。');
    }
    let stream;
    try {
      stream = await navigator.mediaDevices.getUserMedia({
        audio: { echoCancellation: false, noiseSuppression: false, autoGainControl: false, channelCount: 1 },
        video: false,
      });
    } catch (err) {
      throw this._mediaError(err, '麦克风');
    }
    this.activeStream = stream;
    this._watchStream(stream);
    const node = this.ctx.createMediaStreamSource(stream);
    node.connect(this.analyser);
    this.activeNodes.push(node);
    // 注意：麦克风不连接 outGain，避免外放啸叫
  }

  async _startSystem() {
    if (!navigator.mediaDevices || !navigator.mediaDevices.getDisplayMedia) {
      throw new AudioError('当前浏览器不支持系统 / 标签页声音捕获。手机浏览器一般不支持，请改用桌面版 Chrome / Edge，或选择「本地音乐」。');
    }
    let stream;
    try {
      stream = await navigator.mediaDevices.getDisplayMedia({
        video: { frameRate: { ideal: 1 }, width: { max: 640 }, height: { max: 360 } },
        audio: { echoCancellation: false, noiseSuppression: false, autoGainControl: false },
        preferCurrentTab: false,
        selfBrowserSurface: 'exclude',
        systemAudio: 'include',
        surfaceSwitching: 'include',
      });
    } catch (err) {
      throw this._mediaError(err, '系统声音捕获');
    }
    const audioTracks = stream.getAudioTracks();
    if (!audioTracks.length) {
      try { stream.getTracks().forEach((t) => t.stop()); } catch { /* ignore */ }
      throw new AudioError('没有捕获到音频。请重新开启，选择正在放音乐的「标签页 / 整个屏幕」，并勾选「分享音频 / 分享系统声音」。');
    }
    try { stream.getVideoTracks().forEach((t) => t.stop()); } catch { /* ignore */ }
    const audioOnly = new MediaStream(audioTracks);
    this.activeStream = audioOnly;
    this._watchStream(audioOnly);
    const node = this.ctx.createMediaStreamSource(audioOnly);
    node.connect(this.analyser);
    this.activeNodes.push(node);
    // 系统声同样不连接 outGain，避免回授
  }

  _watchStream(stream) {
    for (const track of stream.getAudioTracks()) {
      track.addEventListener('ended', () => {
        if (this.running) this.onEnded('音频源已停止共享或断开');
      });
    }
  }

  _mediaError(err, what) {
    const name = (err && err.name) || '';
    let message;
    if (name === 'NotAllowedError' || name === 'PermissionDeniedError' || name === 'AbortError') {
      message = `${what}权限被拒绝或已取消。请在浏览器地址栏的站点权限中允许后重试。`;
    } else if (name === 'NotFoundError' || name === 'DevicesNotFoundError') {
      message = `没有找到可用的${what}设备。`;
    } else if (name === 'NotReadableError') {
      message = `${what}被其他应用占用或无法读取，请关闭占用后重试。`;
    } else if (name === 'SecurityError') {
      message = `${what}需要安全上下文：请使用 HTTPS 或 localhost 打开本页。`;
    } else if (name === 'NotSupportedError' || !navigator.mediaDevices) {
      message = `当前浏览器或环境不支持${what}。`;
    } else {
      message = `${what}启动失败：${(err && err.message) || err}`;
    }
    return new AudioError(message, err);
  }

  _asAudioError(err, type) {
    if (err instanceof AudioError) return err;
    const label = { demo: '演示音源', file: '本地音乐', mic: '麦克风', system: '系统声音' }[type] || '音源';
    return new AudioError(`${label}启动失败：${(err && err.message) || err}`, err);
  }

  // ================================================================ 停止
  stop() {
    this.running = false;
    if (this.timer) {
      clearInterval(this.timer);
      this.timer = null;
    }
    this._stopDraw();
    this._releaseWakeLock();
    this._cleanupSource();
    this._resetDsp();
    this.metrics = {
      db: { suction: -100, vibration: -100, electric: -100 },
      norms: { suction: 0, vibration: 0, electric: 0 },
      out: { suction: 0, vibration: 0, electric: 0 },
    };
    if (this.mediaEl) {
      try {
        this.mediaEl.pause();
        this.mediaEl.removeAttribute('src');
        this.mediaEl.load();
      } catch { /* ignore */ }
    }
    if (this.mediaObjectUrl) {
      try { URL.revokeObjectURL(this.mediaObjectUrl); } catch { /* ignore */ }
      this.mediaObjectUrl = null;
    }
    this.sourceType = null;
    this._drawFrame(0);
  }

  _cleanupSource() {
    if (this.bufferSource) {
      try { this.bufferSource.stop(); } catch { /* already stopped */ }
      try { this.bufferSource.disconnect(); } catch { /* ignore */ }
      this.bufferSource = null;
    }
    for (const node of this.activeNodes) {
      try { node.disconnect(); } catch { /* ignore */ }
    }
    this.activeNodes = [];
    if (this.activeStream) {
      try { this.activeStream.getTracks().forEach((t) => t.stop()); } catch { /* ignore */ }
      this.activeStream = null;
    }
    if (this._audible && this.analyser && this.outGain) {
      try { this.analyser.disconnect(this.outGain); } catch { /* ignore */ }
      this._audible = false;
    }
    if (this.outGain) {
      try { this.outGain.gain.value = 0; } catch { /* ignore */ }
    }
  }

  dispose() {
    this.stop();
    document.removeEventListener('visibilitychange', this._onVisibility);
  }

  // ================================================================ DSP
  _resetDsp() {
    // 每路的「近 1.8 秒滑窗」：用窗口内的最低 / 最高频谱能量做自适应归一化，
    // 不需要猜测音源音量，也不需要在启动时等待几十秒的缓慢收敛。
    this.windows = { suction: [], vibration: [], electric: [] };
    this.floor = { suction: -110, vibration: -110, electric: -110 };
    this.ceil = { suction: -110, vibration: -110, electric: -110 };
    this.smooth = { suction: 0, vibration: 0, electric: 0 };
    this.norms = { suction: 0, vibration: 0, electric: 0 };
    this.slowTreble = null;
    this.lastPulseAt = -99;
    this.pulseLevel = 0;
    this.pulseHoldUntil = 0;
    this.currentLevels = { suction: 0, vibration: 0, electric: 0 };
  }

  _bandDb(low, high, sampleRate) {
    const n = this.binCount;
    const binHz = sampleRate / this.analyser.fftSize;
    const b0 = Math.max(1, Math.floor(low / binHz));
    const b1 = Math.min(n - 1, Math.ceil(high / binHz));
    if (b1 < b0) return -110;
    const powers = [];
    for (let b = b0; b <= b1; b += 1) {
      let db = this.freq[b];
      if (!Number.isFinite(db)) db = -110;
      db = clamp(db, -110, 0);
      powers.push(Math.pow(10, db / 10));
    }
    // 取能量最高的约 30% bin 求平均：强调能量集中的频段，不让宽带噪声 / 稀疏高音被平均稀释
    powers.sort((a, b) => b - a);
    const k = Math.max(1, Math.ceil(powers.length * 0.3));
    let sum = 0;
    for (let i = 0; i < k; i += 1) sum += powers[i];
    return 10 * Math.log10(sum / k + 1e-20);
  }

  _tick() {
    if (!this.running || !this.analyser) return;
    const now = performance.now();
    const dt = clamp((now - this.lastTick) / 1000, 0.015, 0.3);
    this.lastTick = now;

    this.analyser.getFloatFrequencyData(this.freq);
    const sr = this.ctx.sampleRate;
    const db = {
      suction: this._bandDb(BANDS.suction.low, BANDS.suction.high, sr),
      vibration: this._bandDb(BANDS.vibration.low, BANDS.vibration.high, sr),
      electric: this._bandDb(BANDS.electric.low, BANDS.electric.high, sr),
    };

    // --- 自适应归一化：近 1.8 秒滑窗的最低 / 最高能量决定 0..1 ---
    const WINDOW_MS = 1800;
    for (const m of MOTORS) {
      const cur = db[m];
      const win = this.windows[m];
      win.push([now, cur]);
      while (win.length > 2 && now - win[0][0] > WINDOW_MS) win.shift();
      let lo = Infinity;
      let hi = -Infinity;
      for (const sample of win) {
        if (sample[1] < lo) lo = sample[1];
        if (sample[1] > hi) hi = sample[1];
      }
      this.floor[m] = lo;
      this.ceil[m] = hi;
      const gate = 2.5; // 比窗口最低点高出一点才开始输出，压掉底噪
      const span = Math.max(hi - lo - gate, 7); // 动态范围太小（持续单音）时也不至于噪声放大
      let x = clamp((cur - lo - gate) / span, 0, 1);
      x = clamp(Math.pow(x, 1.15) * this.config.sensitivity, 0, 1);
      this.norms[m] = x;
    }

    const max = this.config.max;
    const en = this.config.enabled;

    // --- 吮吸：低频包络，慢起慢落 ---
    const targetS = en.suction ? max.suction * this.norms.suction : 0;
    let tau = targetS > this.smooth.suction ? 0.10 : 0.38;
    this.smooth.suction += (targetS - this.smooth.suction) * (1 - Math.exp(-dt / tau));

    // --- 震动：中频能量，快速跟随 ---
    const targetV = en.vibration ? max.vibration * this.norms.vibration : 0;
    tau = targetV > this.smooth.vibration ? 0.035 : 0.15;
    this.smooth.vibration += (targetV - this.smooth.vibration) * (1 - Math.exp(-dt / tau));

    // --- 电流：高频瞬态脉冲，带冷却 ---
    const treble = db.electric;
    if (this.slowTreble === null) this.slowTreble = treble;
    const slowBefore = this.slowTreble;
    this.slowTreble += (treble - this.slowTreble) * (1 - Math.exp(-dt / 0.45));
    const rise = treble - slowBefore;
    const tSec = now / 1000;
    if (en.electric && this.norms.electric > 0.12 && rise > 3.0 && tSec - this.lastPulseAt > 0.2) {
      this.lastPulseAt = tSec;
      this.pulseLevel = Math.min(max.electric, Math.max(0, this.norms.electric * max.electric * 1.2));
      this.pulseHoldUntil = tSec + 0.075;
    }
    let targetE = 0;
    if (en.electric) {
      if (tSec < this.pulseHoldUntil) targetE = this.pulseLevel;
      else targetE = this.pulseLevel * Math.exp(-Math.max(0, tSec - this.pulseHoldUntil) / 0.085);
      if (targetE < 0.6) targetE = 0;
    } else {
      this.pulseLevel = 0;
      this.pulseHoldUntil = 0;
    }
    tau = targetE > this.smooth.electric ? 0.012 : 0.075;
    this.smooth.electric += (targetE - this.smooth.electric) * (1 - Math.exp(-dt / tau));
    if (this.smooth.electric < 0.45) this.smooth.electric = 0;

    const levels = {
      suction: clamp(Math.round(this.smooth.suction), 0, Math.round(max.suction)),
      vibration: clamp(Math.round(this.smooth.vibration), 0, Math.round(max.vibration)),
      electric: clamp(Math.round(this.smooth.electric), 0, Math.round(max.electric)),
    };

    this.currentLevels = levels;
    this.metrics = {
      db: { suction: db.suction, vibration: db.vibration, electric: db.electric },
      norms: { ...this.norms },
      out: { ...levels },
    };
    this.onLevels(levels);
  }

  // ================================================================ 屏幕常亮
  async _requestWakeLock() {
    try {
      if ('wakeLock' in navigator && navigator.wakeLock) {
        this._wakeLock = await navigator.wakeLock.request('screen');
        this._wakeLock.addEventListener?.('release', () => { this._wakeLock = null; });
      }
    } catch {
      this._wakeLock = null;
    }
  }

  _releaseWakeLock() {
    try { this._wakeLock?.release(); } catch { /* ignore */ }
    this._wakeLock = null;
  }
}

// ==================================================================== 演示音源
/**
 * 生成一段 122 BPM、16 拍的循环：底鼓 + 贝斯（低频）、琶音（中频）、踩镲噪声（高频）。
 * 纯数学生成，不依赖任何外部音频文件或网络。
 */
function buildDemoBuffer(ctx) {
  const sr = ctx.sampleRate;
  const beat = 60 / 122;
  const beats = 16;
  const dur = beat * beats;
  const len = Math.ceil(sr * dur);
  const buf = ctx.createBuffer(1, len, sr);
  const d = buf.getChannelData(0);

  let seed = 0x9e3779b9 >>> 0;
  const rnd = () => {
    seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0;
    return (seed / 4294967296) * 2 - 1;
  };

  // 底鼓：每拍一次，音高从 ~143Hz 快速下潜到 48Hz
  for (let b = 0; b < beats; b += 1) {
    const s0 = Math.floor(b * beat * sr);
    const n = Math.floor(0.42 * sr);
    for (let i = 0; i < n && s0 + i < len; i += 1) {
      const t = i / sr;
      const phase = 2 * Math.PI * (48 * t + 95 * 0.035 * (1 - Math.exp(-t / 0.035)));
      const env = Math.exp(-t / 0.13) * (1 - Math.exp(-t / 0.002));
      d[s0 + i] += 0.62 * env * Math.sin(phase);
    }
  }

  // 贝斯线：每拍一个音，落在 49–82Hz
  const bassSeq = [55, 55, 65.41, 55, 73.42, 65.41, 55, 49, 55, 55, 65.41, 55, 82.41, 73.42, 65.41, 55];
  for (let b = 0; b < beats; b += 1) {
    const f = bassSeq[b % bassSeq.length];
    const s0 = Math.floor(b * beat * sr);
    const n = Math.floor(0.44 * sr);
    for (let i = 0; i < n && s0 + i < len; i += 1) {
      const t = i / sr;
      const env = (1 - Math.exp(-t / 0.012)) * Math.exp(-t / 0.22);
      const ph = 2 * Math.PI * f * t;
      d[s0 + i] += 0.22 * env * (Math.sin(ph) + 0.35 * Math.sin(2 * ph) + 0.12 * Math.sin(3 * ph));
    }
  }

  // 琶音：八分音符，440–988Hz 温暖拨弦感
  const arp = [440, 554.37, 659.25, 880, 659.25, 554.37, 739.99, 622.25, 440, 659.25, 783.99, 880, 987.77, 880, 739.99, 659.25];
  const step = beat / 2;
  for (let s = 0; s < beats * 2; s += 1) {
    const f = arp[s % arp.length];
    const s0 = Math.floor(s * step * sr);
    const n = Math.floor(0.32 * sr);
    for (let i = 0; i < n && s0 + i < len; i += 1) {
      const t = i / sr;
      const env = (1 - Math.exp(-t / 0.006)) * Math.exp(-t / 0.085);
      const ph = 2 * Math.PI * f * t;
      d[s0 + i] += 0.095 * env * (Math.sin(ph) + 0.35 * Math.sin(2 * ph) + 0.14 * Math.sin(3 * ph));
    }
  }

  // 踩镲：每个八分音符一记高频噪声，反拍更响
  for (let s = 0; s < beats * 2; s += 1) {
    const s0 = Math.floor(s * step * sr);
    const n = Math.floor(0.09 * sr);
    const amp = s % 2 === 1 ? 0.16 : 0.085;
    let prev = 0;
    for (let i = 0; i < n && s0 + i < len; i += 1) {
      const t = i / sr;
      const white = rnd();
      const hp = white - prev; // 一阶高通：保留明亮的高频
      prev = white;
      const env = Math.exp(-t / 0.022) * (1 - Math.exp(-t / 0.001));
      d[s0 + i] += amp * env * hp;
    }
  }

  // 轻微软限幅，避免叠加峰值削波
  for (let i = 0; i < len; i += 1) d[i] = Math.tanh(d[i] * 1.15) * 0.9;
  return buf;
}
