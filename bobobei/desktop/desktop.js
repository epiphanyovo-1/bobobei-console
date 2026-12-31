/* 啵啵贝控制台 · Windows 桌面版外壳
   要求：通过 /desktop?token=... 打开，token 为本机 Python 后端的 owner token。 */
(function () {
  'use strict';
  const $ = (id) => document.getElementById(id);
  const token = new URLSearchParams(location.search).get('token') || '';
  let currentTab = 'studio';
  let state = null;
  let trad = { modes: [], active: null, timer: null, startedAt: 0, cfg: null, random: null };

  const CATEGORY_NAMES = {
    baseline: '基础 · 常驻底噪与日常',
    rhythm: '节奏 · 跟随拍点',
    tease: '边缘 · 起伏与悬停',
    reward: '奖励 · 释放和回甘',
    punishment: '惩罚 · 仅允许时使用（其中有电击项）',
    special: '特别 · 特殊演出'
  };
  const CATEGORY_ORDER = ['baseline', 'rhythm', 'tease', 'reward', 'punishment', 'special'];
  const GAME_TITLES = { game: '打地鼠', snake: '贪吃蛇 · 体温', match3: '消消乐 · 回甘', flap: '扑翅 · 高度驱动', jump: '跳一跳 · 蓄力' };
  let gameConfigs = {};
  let settingsGame = null;
  let settingsDraft = {};

  const BASE_FIELDS = [
    { key: 'dSuction', label: '日常吮吸上限 D吸', min: 1, max: 100, hint: '日常波浪的吮吸基准上限' },
    { key: 'dVibration', label: '日常震动上限 D震', min: 1, max: 100, hint: '日常波浪的震动基准上限' },
    { key: 'pSuction', label: '惩罚吮吸上限 P吸', min: 1, max: 100, hint: '爆表 / 惩罚时上限，自动满足 D吸 ≤ P吸' },
    { key: 'pVibration', label: '惩罚震动上限 P震', min: 1, max: 100, hint: '爆表 / 惩罚时上限，自动满足 D震 ≤ P震' },
    { key: 'cElectric', label: '微电流上限 C电', min: 0, max: 100, unit: '%', hint: '仅在开启下方电击加罚后生效；电脑端还受全局电击上限限制（默认 30）' }
  ];
  const ELECTRIC_CHECK = { key: 'electricEnabled', type: 'check', label: '开启电击加罚（默认关闭；关闭时完全不输出电击）' };
  const GAME_SCHEMAS = {
    game: {
      title: '打地鼠 · 强度与惩罚设置', desc: '对应 Android 端的 GameConfig：连击只在已设定的最大强度内递增；漏掉 / 结束本局进入惩罚模式。',
      fields: [
        { key: 'maxSuction', label: '吮吸最大强度', min: 0, max: 100, hint: '连击 20 连击时达到 100% 映射强度' },
        { key: 'maxVibration', label: '震动最大强度', min: 0, max: 100, hint: '随连击百分比同步缩放' },
        { key: 'maxElectric', label: '电击最大强度', min: 0, max: 15, unit: '%', hint: '短脉冲保护上限为 15；默认 0（关闭）' },
        { key: 'penaltyPercent', label: '惩罚强度（相对最大值的百分比）', min: 0, max: 100, unit: '%', hint: '漏掉或结束本局时按此比例输出最大值' },
        { key: 'penaltySeconds', label: '惩罚持续时间', min: 5, max: 120, unit: '秒', hint: '惩罚期间不能重新开始' }
      ]
    },
    snake: {
      title: '贪吃蛇 · 体温设置', desc: '对应 Android 端 SnakeConfig：每局开始锁定配置，蜕皮 / 爆表结束或中止后可修改，下一局生效。',
      fields: BASE_FIELDS.concat([ELECTRIC_CHECK, { key: 'penaltySeconds', label: '爆表惩罚时长', min: 1, max: 120, unit: '秒', hint: '爆表满档高压持续秒数' }])
    },
    match3: {
      title: '消消乐 · 回甘设置', desc: '对应 Android 端 Match3Config：每局开始前设定；可切换慢品 / 焦糖模式与存货加成。',
      fields: BASE_FIELDS.concat([ELECTRIC_CHECK,
        { key: 'inventoryBonus', type: 'check', label: '存货加成（每个未引爆特殊糖底噪 +5% D吸，最多 +15%）' },
        { key: 'caramelMode', type: 'check', label: '焦糖模式（待机每步限时 10 秒；关闭为慢品无计时）' }])
    },
    flap: {
      title: '扑翅 · 高度驱动设置', desc: '对应 Android 端 FlapConfig：待机 / 结算页可改，第一次起飞锁定本局设置。',
      fields: BASE_FIELDS.concat([ELECTRIC_CHECK,
        { key: 'mode', type: 'select', label: '游戏模式', options: [['standard', '标准版（可收翅安全落地）'], ['hardcore', '硬核版（撞毁必爆表）']] },
        { key: 'burstSeconds', label: '硬核版爆表时长 T爆', min: 1, max: 120, unit: '秒', hint: '仅硬核版使用' }])
    },
    jump: {
      title: '跳一跳 · 蓄力设置', desc: '对应 Android 端 JumpConfig：待机 / 结算可改，第一次按住蓄力时锁定本局设置。',
      fields: BASE_FIELDS.concat([ELECTRIC_CHECK,
        { key: 'mode', type: 'select', label: '游戏模式', options: [['standard', '标准版（有收手）'], ['hardcore', '硬核版（无收手、必爆表）']] },
        { key: 'baseT', label: '标准版基础爆表时长 T基', min: 1, max: 120, unit: '秒', hint: '标准版爆表公式 T=min(15, T基+N)' },
        { key: 'burstSeconds', label: '硬核版固定爆表时长 T爆', min: 1, max: 120, unit: '秒', hint: '仅硬核版使用' },
        { key: 'dwellWave', type: 'check', label: '特殊平台 · 逗留浪（站满 2 秒触发，默认关闭）' },
        { key: 'chargeTick', type: 'check', label: '蓄力滴答（默认关闭）' }])
    }
  };

  function authHeaders() {
    const h = { 'Content-Type': 'application/json' };
    if (token) h['X-Access-Token'] = token;
    return h;
  }

  async function api(path, options) {
    const opts = Object.assign({ method: 'GET', headers: authHeaders() }, options || {});
    if (opts.body && typeof opts.body !== 'string') opts.body = JSON.stringify(opts.body);
    const res = await fetch(path, opts);
    let data = {};
    try { data = await res.json(); } catch (e) {}
    if (!res.ok || data.ok === false) {
      throw new Error(data.message || data.error || ('请求失败（HTTP ' + res.status + '）'));
    }
    return data;
  }

  async function stopDesktop() {
    try { await api('/api/desktop/stop', { method: 'POST', body: {} }); } catch (e) {}
  }

  function stopDesktopBeacon() {
    try { fetch('/api/desktop/stop', { method: 'POST', headers: authHeaders(), body: '{}', keepalive: true }); } catch (e) {}
  }

  function updateConnPill() {
    const dot = $('connDot'), text = $('connText');
    if (!state) { dot.className = 'conn-dot'; text.textContent = token ? '正在连接本地服务…' : '缺少访问令牌'; return; }
    const dev = state.device || {};
    if (dev.connected) {
      dot.className = 'conn-dot ' + (dev.simulated ? 'sim' : 'ok');
      text.textContent = dev.simulated ? '模拟设备 · 无硬件输出' : ('已连接 · ' + (dev.name || dev.address || '啵啵贝'));
    } else {
      dot.className = 'conn-dot bad';
      text.textContent = '设备未连接';
    }
  }

  async function pollState() {
    if (!token) { updateConnPill(); return; }
    try {
      const r = await api('/api/state');
      state = r.state;
    } catch (e) {
      state = null;
    }
    updateConnPill();
  }

  // ------------------------------------------------------------------ 导航
  const recordsUrl = '/api/desktop/records';
  async function loadRecords(clear=false) {
    try {
      const {records,persisted} = await api(recordsUrl,{method:clear?'DELETE':'GET'});
      const list=$('recordRows');
      list.replaceChildren();
      $('clearRecords').disabled=!records.length;
      $('historySummary').textContent=records.length+' 条记录  ·  '+(persisted?'仅保存在本机，最多保留 1,000 条':'写入失败，请检查本地目录权限');
      for (const r of records) {
        const tr=document.createElement('tr');
        const seconds=Math.floor(r.durationMs/1000);
        const duration=seconds<1?'不足 1 秒':seconds<60?seconds+' 秒':Math.floor(seconds/60)+' 分 '+seconds%60+' 秒';
        for (const text of [new Date(r.time).toLocaleString('zh-CN',{hour12:false}), r.project,duration,r.outcome]) {
          const td=document.createElement('td');
          td.textContent=text;
          tr.append(td);
        }
        list.append(tr);
      }
      $('recordEmpty').hidden=!!records.length;
    } catch(e) { $('historySummary').textContent=e.message; }
  }
  $('clearRecords').onclick=()=>{ $('clearPrompt').returnValue=''; $('clearPrompt').showModal(); };
  $('clearPrompt').onclose=()=>{ if ($('clearPrompt').returnValue==='clear') loadRecords(true); };

  const heart=$('heartWindow'), warn=$('heartWarning');
  let session=0, heartBusy=false, demo=false, playing=false, poll=null, cooldown=0;
  const hr=(cmd,body={})=>api('/api/desktop/heart/'+cmd,{method:'POST',body,keepalive:cmd==='leave'||cmd==='stop'});
  const message=text=>{ $('heartMessage').textContent=text; };
  const palette=['#69d7be','#f3b466','#c49bff'];
  ['吮吸','震动','电流'].forEach((name,i)=>{
    const title='<b style="--dot:'+palette[i]+'" class="channel">'+name+'</b>';
    $('channels').insertAdjacentHTML('beforeend',title+['基础','上限'].map((key,j)=>
      '<input type="number" required id="h'+(2*i+j)+'" min="0" max="'+(i===2?15:100)+'" aria-label="'+name+key+'">').join(''));
    $('meters').insertAdjacentHTML('beforeend','<div class="row">'+title+'<span id="meter'+i+'"></span></div><progress id="bar'+i+'" style="accent-color:'+palette[i]+'" value="0" max="100"></progress>');
  });
  function showHeart(r) {
    const ended=playing&&!r.running;
    playing=r.running;
    if(ended) {
      cooldown=Date.now()+1500;
      message(r.message||'已停止');
    }
    $('bpm').textContent=r.bpm||'—';
    $('bandState').textContent=r.sensor;
    $('bandSetup').hidden=playing||demo;
    $('demoBox').hidden=!demo;
    $('heartForm').hidden=playing;
    $('timerBox').hidden=$('meters').hidden=$('stopHeart').hidden=!playing;
    $('startHeart').hidden=playing;
    $('startHeart').disabled=heartBusy||Date.now()<cooldown;
    if(playing) {
      $('countdown').textContent=[Math.floor(r.remain/60), r.remain%60].map(i=>String(i).padStart(2,'0')).join(':');
      $('heartOrigin').textContent='起始 '+r.origin+' bpm   ·   '+r.config[7]+' bpm 停止';
      r.levels.forEach((n,i)=>{
        const cap=r.config[2*i+1];
        $('meter'+i).textContent=cap?n+' / '+cap:'已关闭';
        $('bar'+i).value=cap?100*n/cap:0;
      });
    }
  }
  async function watchHeart(id) {
    if(id!==session||!heart.open)return;
    try {
      if(!heartBusy){
        if(demo)await hr('demo',{bpm:Number($('demoRate').value)});
        if(id!==session||!heart.open)return;
        const previous=playing;
        const r=await hr('state',{active:playing&&!document.hidden});
        if(id===session&&!heartBusy&&previous===playing)showHeart(r);
      }
    } catch(e){ if(id===session)message('本机服务连接中断，请检查设备并手动关机'); }
    if(id===session)poll=setTimeout(()=>watchHeart(id),400);
  }
  $('heartCard').onclick=()=>{warn.returnValue='';warn.showModal();};
  warn.onclose=async()=>{
    if(warn.returnValue!=='continue')return;
    const id=++session;
    $('bandSetup').hidden=$('demoBox').hidden=true;
    $('meters').hidden=$('timerBox').hidden=$('stopHeart').hidden=true;
    $('heartForm').hidden=$('startHeart').hidden=false;
    message('');heart.showModal();
    $('bands').replaceChildren();
    $('startHeart').disabled=true;
    $('bpm').textContent='—';
    $('demoRate').value=80;
    $('demoValue').textContent='80';
    try {
      const r=await hr('state');
      if(id!==session)return;
      demo=r.simulate;
      r.config.forEach((v,i)=>$('h'+i).value=v);
      showHeart(r);
      if(!r.connected)message('请先在声控台连接设备');
      watchHeart(id);
    }catch(e){ message(e.message); }
  };
  $('demoRate').oninput=e=>$('demoValue').textContent=e.target.value;
  $('bandScan').onclick=async()=>{
    const id=session;
    $('bands').replaceChildren();
    $('bandScan').disabled=true;
    message('正在搜索附近的心率广播…');
    try {
      const r=await hr('scan');
      if(id!==session)return;
      message(r.devices.length?'请选择手环':'未找到广播，请检查手环设置');
      for(const device of r.devices){
        const b=document.createElement('button');
        b.className='btn';b.textContent=device.name;
        b.onclick=async()=>{
          $('bands').replaceChildren();
          message('正在连接…');
          try{await hr('connect',{address:device.address});if(id===session)message('');}
          catch(e){if(id===session)message(e.message);}
        };
        $('bands').append(b);
      }
    }catch(e){if(id===session)message(e.message);}
    finally{$('bandScan').disabled=false;}
  };
  $('heartForm').onsubmit=async e=>{
    e.preventDefault();
    if(heartBusy||playing||Date.now()<cooldown)return;
    const id=session;
    const config=Array.from({length:8},(_,i)=>$('h'+i).valueAsNumber);
    heartBusy=true; $('startHeart').disabled=true; message('');
    try {
      const r=await hr('start',{config});
      if(id===session)showHeart(r);
      else await hr('stop');
    }catch(e){if(id===session)message(e.message);}
    finally{heartBusy=false;}
  };
  $('stopHeart').onclick=async()=>{
    heartBusy=true;
    try{showHeart(await hr('stop'));}
    catch(e){message('无法确认停止，请立即用设备电源键关机');}
    finally{heartBusy=false;}
  };
  function leaveHeart(){
    if(!heart.open)return;
    session++;clearTimeout(poll);
    playing=false;
    heart.close();
    hr('leave').catch(()=>alert('无法确认归零，请检查设备电源'));
  }
  $('leaveHeart').onclick=leaveHeart;
  heart.oncancel=e=>{e.preventDefault();leaveHeart();};
  document.addEventListener('visibilitychange',()=>{if(document.hidden)leaveHeart();});
  window.addEventListener('pagehide',leaveHeart);
  window.addEventListener('blur',()=>{if(heart.open&&(playing||heartBusy))leaveHeart();});


  function switchTab(name) {
    if (name === currentTab) return;
    // 离开任何桌面输出页面前归零
    if (currentTab === 'edgeing') {
      try { $('edgeingFrame').contentWindow.BoboEdgeing && $('edgeingFrame').contentWindow.BoboEdgeing.forceStop(); } catch (e) {}
    }
    if (currentTab === 'traditional' || currentTab === 'games' || currentTab === 'edgeing') {
      stopTraditional(false);
      stopDesktop();
    }
    if (currentTab === 'games') leaveGameStage(true);
    currentTab = name;
    document.querySelectorAll('.nav-btn').forEach(b => b.classList.toggle('active', b.dataset.tab === name));
    document.querySelectorAll('.panel').forEach(p => p.classList.toggle('active', p.id === 'panel-' + name));
    ensureFrame(name);
    if(name==="records") {
      loadRecords();
      setTimeout(()=>{ if(currentTab==='records')loadRecords(); },400);
    }
  }

  function ensureFrame(name) {
    if (!token) return;
    const q = encodeURIComponent(token);
    if (name === 'studio' && !$('studioFrame').src) {
      $('studioFrame').src = '/?token=' + q;
    }
    if (name === 'edgeing' && !$('edgeingFrame').src) {
      $('edgeingFrame').src = '/desktop-assets/edgeing/index.html?token=' + q;
    }
  }

  // ------------------------------------------------------------------ 传统模式
  async function loadModes() {
    if (trad.modes.length) return;
    try {
      const res = await fetch('/desktop-assets/modes.json');
      const data = await res.json();
      trad.modes = data.modes || [];
      trad.tickMs = data.tick_ms || 250;
      renderModes();
    } catch (e) {
      $('tradGrid').innerHTML = '<div class="trad-empty">预设加载失败：' + escapeHtml(e.message) + '</div>';
    }
  }

  function escapeHtml(s) {
    return String(s == null ? '' : s).replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
  }

  function modeMeta(m) {
    const bits = [];
    if (m.loop) bits.push('循环');
    else if (m.duration_ms) bits.push(Math.round(m.duration_ms / 100) / 10 + ' 秒');
    if (m.e && m.e.requires_opt_in) bits.push('电击需开启');
    return bits.join(' · ');
  }

  function renderModes() {
    const grid = $('tradGrid');
    const groups = {};
    trad.modes.forEach(m => { (groups[m.category] || (groups[m.category] = [])).push(m); });
    grid.innerHTML = '';
    CATEGORY_ORDER.concat(Object.keys(groups).filter(c => !CATEGORY_ORDER.includes(c))).forEach(cat => {
      if (!groups[cat]) return;
      const wrap = document.createElement('section');
      wrap.className = 'trad-group';
      const title = document.createElement('div');
      title.className = 'trad-group-title';
      title.innerHTML = escapeHtml(CATEGORY_NAMES[cat] || cat) + ' <small>' + groups[cat].length + ' 个</small>';
      wrap.appendChild(title);
      const cards = document.createElement('div');
      cards.className = 'trad-cards';
      groups[cat].forEach(m => {
        const b = document.createElement('button');
        b.type = 'button';
        b.className = 'trad-btn' + (m.e && m.e.requires_opt_in ? ' electric' : '');
        b.dataset.id = m.id;
        b.innerHTML = '<b>' + escapeHtml(m.name) + '</b><small>' + escapeHtml(modeMeta(m)) + '</small>';
        b.addEventListener('click', () => startTraditional(m));
        cards.appendChild(b);
      });
      wrap.appendChild(cards);
      grid.appendChild(wrap);
    });
  }

  function randRange(range) {
    if (!Array.isArray(range)) return Number(range) || 0;
    const lo = Number(range[0]) || 0, hi = Number(range[1]) || lo;
    return lo + Math.random() * (hi - lo);
  }

  function evalSuction(p, t) {
    if (!p || p.type === 'none') return 0;
    switch (p.type) {
      case 'const': return Number(p.level) || 0;
      case 'sine': { const mid = (p.min + p.max) / 2; return mid + (p.max - p.min) / 2 * Math.sin(2 * Math.PI * t / (p.period_ms || 4000)); }
      case 'triangle': {
        const period = p.period_ms || 4000, u = ((t % period) + period) % period / period;
        return p.min + (p.max - p.min) * (1 - Math.abs(u * 2 - 1));
      }
      case 'keyframes': {
        const k = p.keyframes || []; if (!k.length) return 0;
        let end = k[k.length - 1][0];
        let tt = t;
        if (trad.cfg && trad.cfg.loop && end > 0 && t > end) tt = t % end;
        if (tt <= k[0][0]) return k[0][1];
        for (let i = 1; i < k.length; i++) {
          if (tt <= k[i][0]) {
            const a = k[i - 1], b = k[i], span = Math.max(1, b[0] - a[0]);
            return a[1] + (b[1] - a[1]) * (tt - a[0]) / span;
          }
        }
        return k[k.length - 1][1];
      }
      case 'stairs': {
        const steps = p.steps || []; let total = steps.reduce((s, x) => s + x[0], 0) || 1;
        let tt = t;
        if (trad.cfg && trad.cfg.loop) tt = t % total;
        else if (t > total) return 0;
        let acc = 0;
        for (const st of steps) { acc += st[0]; if (tt < acc) return st[1]; }
        return 0;
      }
      case 'decay': {
        if (t > (p.duration_ms || 4000)) return 0;
        const prog = Math.min(1, t / (p.duration_ms || 4000));
        const base = p.from + (p.to - p.from) * prog;
        const rip = Math.sin(2 * Math.PI * t / (p.ripple_period_ms || 4000)) * (p.ripple_depth_pct || 0) / 100 * Math.abs(p.from);
        return Math.max(0, base + rip);
      }
      case 'ramp_hold': {
        if (t < (p.rise_ms || 2500)) return p.from + (p.to - p.from) * t / (p.rise_ms || 2500);
        const dur = trad.cfg && trad.cfg.duration_ms;
        if (dur && t > dur) return Number(p.release_drop_to) || 0;
        return p.to;
      }
      case 'relative_swell': {
        const d = p.duration_ms || 400;
        if (t > d) return 0;
        return (Number(p.delta) || 0) * Math.sin(Math.PI * t / d);
      }
      default: return 0;
    }
  }

  function evalVibration(p, t) {
    if (!p || p.type === 'none') return 0;
    switch (p.type) {
      case 'const': return Number(p.level) || 0;
      case 'seq': {
        const segs = p.segments || []; const cycle = p.period_ms || segs.reduce((s, x) => s + x[0], 0) || 1;
        const pos = ((t % cycle) + cycle) % cycle; let acc = 0;
        for (const seg of segs) { if (pos < acc + seg[0]) return seg[1]; acc += seg[0]; }
        return 0;
      }
      case 'events': return (p.events || []).some(ev => t >= ev[0] && t < ev[0] + ev[1]) ? (() => { for (const ev of p.events) if (t >= ev[0] && t < ev[0] + ev[1]) return ev[2]; return 0; })() : 0;
      case 'random_sparse': {
        const r = trad.random;
        while (r.nextSparse <= t) {
          r.pulses.push([r.nextSparse, r.nextSparse + (p.pulse_ms || 120), randRange(p.level)]);
          r.nextSparse += randRange(p.gap_ms);
        }
        r.pulses = r.pulses.filter(x => x[1] > t - 1000);
        const a = r.pulses.find(x => t >= x[0] && t < x[1]); return a ? a[2] : 0;
      }
      case 'random_burst': {
        const r = trad.random;
        while (r.nextBurst <= t) {
          let at = r.nextBurst; const n = Math.round(randRange(p.burst_count));
          for (let i = 0; i < n; i++) {
            r.pulses.push([at, at + (p.pulse_ms || 120), randRange(p.level)]);
            at += (p.pulse_ms || 120) + (p.intra_gap_ms || 120);
          }
          r.nextBurst += randRange(p.silence_ms);
        }
        r.pulses = r.pulses.filter(x => x[1] > t - 1000);
        const a = r.pulses.find(x => t >= x[0] && t < x[1]); return a ? a[2] : 0;
      }
      case 'bernoulli': {
        const r = trad.random;
        if (t < r.bernUntil) return r.bernLevel;
        if (Math.random() < (Number(p.probability) || 0.5)) {
          r.bernUntil = t + (p.pulse_ms || 120); r.bernLevel = randRange(p.level); return r.bernLevel;
        }
        return 0;
      }
      case 'on_release': {
        const dur = trad.cfg && trad.cfg.duration_ms;
        if (dur && t > dur - (p.duration_ms || 150) && t <= dur) return Number(p.level) || 0;
        return 0;
      }
      default: return 0;
    }
  }

  function evalElectric(p, t, vLevel) {
    if (!p || p.type === 'off') return 0;
    if (p.requires_opt_in && !$('electricOptIn').checked) return 0;
    if (p.type === 'gate_sync_with_v') return vLevel > 0 ? (Number(p.level) || 0) : 0;
    if (p.type === 'pulse_periodic') return (t % (p.period_ms || 2000)) < (p.duration_ms || 120) ? (Number(p.level) || 0) : 0;
    return 0;
  }

  function resetRandom(m) {
    const v = m.v || {};
    return {
      pulses: [],
      nextSparse: v.type === 'random_sparse' ? randRange(v.gap_ms) : 0,
      nextBurst: v.type === 'random_burst' ? randRange(v.silence_ms) : 0,
      bernUntil: 0, bernLevel: 0
    };
  }

  function tickTraditional() {
    if (!trad.cfg) return;
    const m = trad.cfg, t = performance.now() - trad.startedAt;
    if (!m.loop && m.duration_ms && t > m.duration_ms + 120) {
      finishTraditional('预设完成，已停止并归零');
      return;
    }
    const s = Math.max(0, evalSuction(m.s, t));
    const v = Math.max(0, evalVibration(m.v, t));
    const e = Math.max(0, evalElectric(m.e, t, v));
    const r = (x) => Math.max(0, Math.min(100, Math.round(x)));
    const out = { suction: r(s), vibration: r(v), electric: r(e) };
    $('tradLevels').textContent = '吮吸 ' + out.suction + ' · 震动 ' + out.vibration + ' · 电击 ' + out.electric;
    api('/api/desktop/output', { method: 'POST', body: out }).catch(() => {});
  }

  async function startTraditional(m) {
    if (m.e && m.e.requires_opt_in && !$('electricOptIn').checked) {
      $('tradStatus').textContent = '该预设需要先勾选「允许需要主动开启的电击模式」。';
      return;
    }
    try {
      await api('/api/desktop/start', { method: 'POST', body: { mode: 'traditional:' + m.key } });
    } catch (e) {
      $('tradStatus').textContent = e.message;
      return;
    }
    clearInterval(trad.timer);
    trad.active = m;
    trad.cfg = m;
    trad.startedAt = performance.now();
    trad.random = resetRandom(m);
    document.querySelectorAll('.trad-btn').forEach(b => b.classList.toggle('active', Number(b.dataset.id) === m.id));
    $('tradLiveDot').classList.add('on');
    $('tradStatus').textContent = '正在运行：' + m.name + (m.loop ? '（循环，点击停止或切换预设结束）' : '（有限时长，到点自动停止）');
    tickTraditional();
    trad.timer = setInterval(tickTraditional, trad.tickMs || 250);
  }

  function stopTraditional(showStatus) {
    clearInterval(trad.timer);
    trad.timer = null;
    trad.active = null;
    trad.cfg = null;
    $('tradLiveDot').classList.remove('on');
    document.querySelectorAll('.trad-btn').forEach(b => b.classList.remove('active'));
    $('tradLevels').textContent = '吮吸 0 · 震动 0 · 电击 0';
    if (showStatus !== false) $('tradStatus').textContent = '已停止并归零。';
    if (showStatus !== false) {
      api('/api/desktop/stop', { method: 'POST', body: {} }).catch(() => {});
    }
  }

  function finishTraditional(message) {
    stopTraditional(true);
    $('tradStatus').textContent = message;
  }

  // ------------------------------------------------------------------ 小游戏
  let activeGame = null;
  function openGame(name) {
    if (!token) return;
    activeGame = name;
    $('gameMenu').classList.add('hide');
    $('gameStage').classList.add('show');
    $('gameStageTitle').textContent = GAME_TITLES[name] || name;
    $('gameFrame').src = '/desktop-assets/games/' + name + '/index.html?token=' + encodeURIComponent(token) + '&t=' + Date.now();
  }

  function leaveGameStage(silent) {
    if (!activeGame) return;
    activeGame = null;
    const w = $('gameFrame').contentWindow;
    try {
      ['BoboMole', 'BoboSnake', 'BoboMatch3', 'BoboFlap', 'BoboJump'].forEach(n => {
        const b = w && w[n];
        if (b && typeof b.forceStop === 'function') b.forceStop('已离开小游戏，本局结束');
      });
    } catch (e) {}
    $('gameFrame').src = 'about:blank';
    $('gameStage').classList.remove('show');
    $('gameMenu').classList.remove('hide');
    if (!silent) {
      stopDesktop();
    }
  }

  // ------------------------------------------------------------------ 小游戏设置（强度 / 模式）
  function cfgKeyFor(gameKey) { return gameKey === 'game' ? 'mole' : gameKey; }

  async function loadGameConfigs() {
    try {
      const r = await api('/api/desktop/game-config');
      gameConfigs = r.configs || {};
      updateGameConfigSummaries();
    } catch (e) { /* 设置加载失败时保留默认摘要 */ }
  }

  function gameConfigSummary(gameKey) {
    const cfg = gameConfigs[cfgKeyFor(gameKey)];
    if (!cfg) return '';
    if (gameKey === 'game') {
      return '上限 吮' + cfg.maxSuction + ' / 震' + cfg.maxVibration + ' / 电' + cfg.maxElectric + ' · 惩罚 ' + cfg.penaltyPercent + '% × ' + cfg.penaltySeconds + 's';
    }
    const elec = cfg.electricEnabled ? ('电' + cfg.cElectric) : '电流关闭';
    const base = '吮吸 ' + cfg.dSuction + ' / ' + cfg.pSuction + '   ·   震动 ' + cfg.dVibration + ' / ' + cfg.pVibration + '   ·   ' + elec;
    if (gameKey === 'snake') return base + ' · 惩罚' + cfg.penaltySeconds + 's';
    if (gameKey === 'match3') return base + ' · ' + (cfg.caramelMode ? '焦糖' : '慢品') + (cfg.inventoryBonus ? ' · 存货加成' : '');
    if (gameKey === 'flap') return (cfg.mode === 'hardcore' ? '硬核版' : '标准版') + ' · ' + base + ' · 爆表' + cfg.burstSeconds + 's';
    if (gameKey === 'jump') return (cfg.mode === 'hardcore' ? '硬核版' : '标准版') + ' · ' + base + ' · T基' + cfg.baseT + 's/T爆' + cfg.burstSeconds + 's' + (cfg.dwellWave ? ' · 逗留浪' : '') + (cfg.chargeTick ? ' · 蓄力滴答' : '');
    return base;
  }

  function updateGameConfigSummaries() {
    ['game', 'snake', 'match3', 'flap', 'jump'].forEach(g => {
      const el = $('gcCfg-' + g);
      if (el) el.textContent = gameConfigSummary(g);
    });
  }

  function renderGameSettings() {
    const gameKey = settingsGame;
    const schema = GAME_SCHEMAS[gameKey];
    if (!schema) return;
    $('gameSettingsTitle').textContent = schema.title;
    $('gameSettingsDesc').textContent = schema.desc;
    $('gameSettingsMsg').textContent = '';
    const body = $('gameSettingsBody');
    body.innerHTML = '';
    schema.fields.forEach(f => {
      if (f.type === 'check') {
        const lab = document.createElement('label');
        lab.className = 'field-check full';
        const cb = document.createElement('input');
        cb.type = 'checkbox'; cb.checked = !!settingsDraft[f.key]; cb.dataset.key = f.key;
        const span = document.createElement('span'); span.textContent = f.label;
        lab.appendChild(cb); lab.appendChild(span);
        cb.addEventListener('change', () => { settingsDraft[f.key] = cb.checked; });
        body.appendChild(lab);
        return;
      }
      if (f.type === 'select') {
        const box = document.createElement('div');
        box.className = 'field-box';
        const top = document.createElement('div');
        top.className = 'field-top'; top.innerHTML = '<b>' + escapeHtml(f.label) + '</b>';
        const sel = document.createElement('select');
        sel.dataset.key = f.key;
        (f.options || []).forEach(([val, label]) => {
          const o = document.createElement('option'); o.value = val; o.textContent = label; sel.appendChild(o);
        });
        sel.value = settingsDraft[f.key] || (f.options && f.options[0] && f.options[0][0]) || 'standard';
        sel.addEventListener('change', () => { settingsDraft[f.key] = sel.value; });
        box.appendChild(top); box.appendChild(sel);
        body.appendChild(box);
        return;
      }
      // range + number
      const box = document.createElement('div');
      box.className = 'field-box';
      const top = document.createElement('div');
      top.className = 'field-top';
      const name = document.createElement('span'); name.textContent = f.label;
      const valWrap = document.createElement('span');
      const num = document.createElement('input');
      num.type = 'number'; num.className = 'num'; num.min = f.min; num.max = f.max; num.step = 1;
      num.value = String(settingsDraft[f.key] ?? f.min);
      const unit = document.createElement('span'); unit.textContent = ' ' + (f.unit || '');
      valWrap.appendChild(num); valWrap.appendChild(unit);
      top.appendChild(name); top.appendChild(valWrap);
      const range = document.createElement('input');
      range.type = 'range'; range.min = f.min; range.max = f.max; range.step = 1; range.value = String(settingsDraft[f.key] ?? f.min);
      range.setAttribute('data-range', f.key);
      const sync = (v, from) => {
        let n = Math.max(f.min, Math.min(f.max, Math.round(Number(v) || 0)));
        settingsDraft[f.key] = n;
        num.value = String(n); range.value = String(n);
        if (from === 'num') { /* range already synced */ }
      };
      range.addEventListener('input', () => sync(range.value, 'range'));
      num.addEventListener('input', () => sync(num.value, 'num'));
      num.addEventListener('blur', () => sync(num.value, 'num'));
      box.appendChild(top); box.appendChild(range);
      if (f.hint) { const hint = document.createElement('div'); hint.className = 'field-hint'; hint.textContent = f.hint; box.appendChild(hint); }
      body.appendChild(box);
    });
  }

  async function openGameSettings(gameKey) {
    const cfgKey = cfgKeyFor(gameKey);
    try {
      const r = await api('/api/desktop/game-config?game=' + encodeURIComponent(cfgKey));
      gameConfigs[cfgKey] = r.config;
    } catch (e) {
      if (!gameConfigs[cfgKey]) { alert('读取游戏设置失败：' + e.message); return; }
    }
    settingsGame = gameKey;
    settingsDraft = Object.assign({}, gameConfigs[cfgKey]);
    $('gameSettingsKicker').textContent = 'GAME SETTINGS · ' + (GAME_TITLES[gameKey] || gameKey);
    renderGameSettings();
    $('gameSettingsModal').classList.remove('hidden');
  }

  function closeGameSettings() {
    $('gameSettingsModal').classList.add('hidden');
    settingsGame = null;
  }

  async function saveGameSettings(reset) {
    if (!settingsGame) return;
    const gameKey = settingsGame;
    const cfgKey = cfgKeyFor(gameKey);
    const body = reset ? { game: cfgKey, reset: true } : { game: cfgKey, config: settingsDraft };
    $('gameSettingsMsg').textContent = reset ? '正在恢复默认…' : '正在保存…';
    try {
      const r = await api('/api/desktop/game-config', { method: 'POST', body });
      gameConfigs = r.configs || gameConfigs;
      gameConfigs[cfgKey] = r.config;
      settingsDraft = Object.assign({}, r.config);
      updateGameConfigSummaries();
      renderGameSettings();
      $('gameSettingsMsg').textContent = '已保存到本机' + (reset ? '（已恢复默认值）' : '') + '；新配置将在下一局生效。';
      // 若该游戏页面正打开：归零并重新加载，让配置摘要和下一局立即使用新配置
      if (activeGame === gameKey) {
        await stopDesktop();
        const frame = $('gameFrame');
        frame.src = '/desktop-assets/games/' + gameKey + '/index.html?token=' + encodeURIComponent(token) + '&t=' + Date.now();
      }
    } catch (e) {
      $('gameSettingsMsg').textContent = '保存失败：' + e.message;
    }
  }

  // ------------------------------------------------------------------ 桌面版检查更新
  const updateState = { phase: 'idle', info: null, pollTimer: null };

  function plainUpdateNotes(markdown) {
    return String(markdown || '')
      .replace(/^#{1,6}\s*/gm, '')
      .replace(/\*\*/g, '')
      .replace(/`/g, '')
      .replace(/^>\s?/gm, '')
      .replace(/^- /gm, '• ')
      .trim();
  }

  function showUpdateCheck(r, silent) {
    updateState.info = r;
    updateState.phase = 'available';
    $('updateModal').classList.remove('hidden');
    $('updateKicker').textContent = r.has_update ? 'UPDATE AVAILABLE · 发现新版本' : 'DESKTOP UPDATE · 检查更新';
    $('updateTitle').textContent = r.has_update ? ('发现新版本 v' + r.latest) : (r.asset ? '当前已是最新版本' : '未找到桌面版更新包');
    const rows = [];
    rows.push('<div class="update-version-row"><b>当前版本 v' + escapeHtml(r.current) + '</b>' +
      (r.latest ? '<span class="uv-badge">Release ' + escapeHtml(r.tag || '') + '</span><span class="uv-badge ' + (r.has_update ? 'new' : '') + '">最新 v' + escapeHtml(r.latest) + '</span>' : '') + '</div>');
    rows.push('<div>' + escapeHtml(r.message || '') + '</div>');
    if (r.has_update && r.asset) {
      const mb = r.asset.size ? (r.asset.size / 1048576).toFixed(1) + ' MB' : '大小未知';
      rows.push('<div style="margin-top:8px;font-size:11.5px;color:var(--faint)">更新包：' + escapeHtml(r.asset.name) + ' · ' + mb + '</div>');
      rows.push('<div style="font-size:11px;color:var(--faint);word-break:break-all">SHA-256：' + escapeHtml(r.asset.sha256 || '缺少摘要（将拒绝下载）') + '</div>');
    }
    const notes = plainUpdateNotes(r.notes);
    if (notes) rows.push('<div class="update-notes">' + escapeHtml(notes) + '</div>');
    $('updateBody').innerHTML = rows.join('');
    $('updateProgress').classList.add('hidden');
    $('updateBar').style.width = '0%';
    $('updateMsg').textContent = '';
    $('btnUpdateAction').classList.add('hidden');
    $('btnUpdateAction').disabled = false;
    $('btnUpdateClose').disabled = false;
    $('btnUpdateLater').textContent = r.has_update ? '稍后' : '关闭';
    $('btnUpdateLater').classList.remove('hidden');
    $('btnUpdateLater').disabled = false;
    if (r.has_update && r.asset) {
      $('btnUpdateAction').textContent = '立即更新';
      $('btnUpdateAction').classList.remove('hidden');
      $('btnUpdateAction').disabled = !r.asset.sha256;
      if (!r.asset.sha256) $('updateMsg').textContent = '该更新资产缺少 SHA-256 摘要，已禁用自动更新，请手动下载。';
      $('updateManualLink').href = r.asset.url || '#';
      $('updateManualLink').classList.remove('hidden');
    } else {
      $('updateManualLink').classList.add('hidden');
    }
    if (silent && !r.has_update) $('updateModal').classList.add('hidden');
  }

  function closeUpdateModal() {
    if (updateState.phase === 'applying') return;
    $('updateModal').classList.add('hidden');
    if (updateState.pollTimer) { clearTimeout(updateState.pollTimer); updateState.pollTimer = null; }
  }

  async function checkForUpdate(silent) {
    const btn = $('btnCheckUpdate');
    if (btn.disabled) return;
    btn.disabled = true;
    btn.textContent = '检查中…';
    try {
      const r = await api('/api/desktop/update/check');
      showUpdateCheck(r, !!silent);
    } catch (e) {
      if (!silent) {
        updateState.phase = 'idle';
        $('updateModal').classList.remove('hidden');
        $('updateKicker').textContent = 'DESKTOP UPDATE · 检查失败';
        $('updateTitle').textContent = '检查更新失败';
        $('updateBody').innerHTML = '<div>' + escapeHtml(e.message) + '</div><div style="margin-top:8px;font-size:11.5px;color:var(--faint)">请检查网络能否访问 GitHub Releases，或稍后重试。</div>';
        $('updateProgress').classList.add('hidden');
        $('updateMsg').textContent = '';
        $('btnUpdateAction').classList.add('hidden');
        $('updateManualLink').classList.add('hidden');
        $('btnUpdateLater').textContent = '关闭';
        $('btnUpdateLater').disabled = false;
      }
    } finally {
      btn.disabled = false;
      btn.textContent = '⟳ 检查更新';
    }
  }

  async function startUpdateDownload() {
    updateState.phase = 'downloading';
    $('btnUpdateAction').disabled = true;
    $('btnUpdateLater').disabled = true;
    $('updateMsg').textContent = '正在准备下载…';
    $('updateProgress').classList.remove('hidden');
    $('updateBar').style.width = '0%';
    try {
      await api('/api/desktop/update/download', { method: 'POST', body: {} });
      pollUpdateStatus();
    } catch (e) {
      updateState.phase = 'available';
      $('btnUpdateAction').disabled = false;
      $('btnUpdateLater').disabled = false;
      $('updateMsg').textContent = e.message;
    }
  }

  async function pollUpdateStatus() {
    if (updateState.phase !== 'downloading') return;
    try {
      const r = await api('/api/desktop/update/status');
      const st = r.status || {};
      $('updateMsg').textContent = st.message || '';
      if (st.state === 'downloading') {
        $('updateBar').style.width = Math.max(2, Math.min(99, st.progress || 0)) + '%';
        updateState.pollTimer = setTimeout(pollUpdateStatus, 450);
        return;
      }
      if (st.state === 'ready') {
        updateState.phase = 'ready';
        $('updateBar').style.width = '100%';
        $('btnUpdateAction').textContent = '立即安装并重启';
        $('btnUpdateAction').classList.remove('hidden');
        $('btnUpdateAction').disabled = false;
        $('btnUpdateLater').disabled = false;
        $('updateMsg').textContent = '下载完成，SHA-256 校验通过。';
        return;
      }
      // error 或其他状态
      updateState.phase = 'available';
      $('btnUpdateAction').textContent = '重试更新';
      $('btnUpdateAction').disabled = false;
      $('btnUpdateLater').disabled = false;
      $('updateMsg').textContent = st.message || '下载失败，请稍后重试。';
    } catch (e) {
      updateState.phase = 'available';
      $('btnUpdateAction').disabled = false;
      $('btnUpdateLater').disabled = false;
      $('updateMsg').textContent = '查询下载状态失败：' + e.message;
    }
  }

  async function applyUpdateNow() {
    updateState.phase = 'applying';
    $('btnUpdateAction').disabled = true;
    $('btnUpdateLater').disabled = true;
    $('btnUpdateClose').disabled = true;
    $('updateMsg').textContent = '正在准备退出并替换程序…';
    try {
      const r = await api('/api/desktop/update/apply', { method: 'POST', body: {} });
      $('updateMsg').textContent = r.message || '正在应用更新，程序即将退出并自动重启…';
    } catch (e) {
      updateState.phase = 'ready';
      $('btnUpdateAction').disabled = false;
      $('btnUpdateAction').textContent = '立即安装并重启';
      $('btnUpdateLater').disabled = false;
      $('btnUpdateClose').disabled = false;
      $('updateMsg').textContent = '无法应用更新：' + e.message;
    }
  }

  // ------------------------------------------------------------------ 事件绑定
  function bind() {
    document.querySelectorAll('.nav-btn').forEach(b => b.addEventListener('click', () => switchTab(b.dataset.tab)));
    $('connPill').addEventListener('click', () => switchTab('studio'));

    $('btnTradStop').addEventListener('click', () => { finishTraditional('已停止并归零。'); });
    $('electricOptIn').addEventListener('change', () => {
      const cb = $('electricOptIn');
      cb.closest('.optin').classList.toggle('on', cb.checked);
      if (!cb.checked && trad.active && trad.active.e && trad.active.e.requires_opt_in) {
        finishTraditional('已关闭电击许可，电击类预设已停止并归零。');
      }
    });
    $('btnGameBack').addEventListener('click', () => leaveGameStage(false));
    document.querySelectorAll('.game-card[data-game]').forEach(c => c.addEventListener('click', (e) => {
      const gear = e.target.closest ? e.target.closest('.gc-gear') : null;
      if (gear) {
        e.preventDefault();
        e.stopPropagation();
        openGameSettings(c.dataset.game);
        return;
      }
      openGame(c.dataset.game);
    }));
    $('btnGameSettings').addEventListener('click', () => { if (activeGame) openGameSettings(activeGame); });
    $('btnSettingsClose').addEventListener('click', closeGameSettings);
    $('btnSettingsCancel').addEventListener('click', closeGameSettings);
    $('btnSettingsSave').addEventListener('click', () => saveGameSettings(false));
    $('btnSettingsReset').addEventListener('click', () => saveGameSettings(true));
    $('gameSettingsModal').addEventListener('click', (e) => { if (e.target === $('gameSettingsModal')) closeGameSettings(); });
    document.addEventListener('keydown', (e) => {
      if (e.key === 'Escape' && !$('gameSettingsModal').classList.contains('hidden')) closeGameSettings();
      if (e.key === 'Escape' && !$('updateModal').classList.contains('hidden')) closeUpdateModal();
    });

    $('btnCheckUpdate').addEventListener('click', () => checkForUpdate(false));
    $('btnUpdateClose').addEventListener('click', closeUpdateModal);
    $('btnUpdateLater').addEventListener('click', closeUpdateModal);
    $('btnUpdateAction').addEventListener('click', () => {
      if (updateState.phase === 'available') startUpdateDownload();
      else if (updateState.phase === 'ready') applyUpdateNow();
    });
    $('updateModal').addEventListener('click', (e) => { if (e.target === $('updateModal')) closeUpdateModal(); });

    window.addEventListener('beforeunload', () => {
      if (currentTab === 'edgeing') {
        try { $('edgeingFrame').contentWindow.BoboEdgeing && $('edgeingFrame').contentWindow.BoboEdgeing.forceStop(); } catch (e) {}
      }
      stopDesktopBeacon();
    });
    window.addEventListener('pagehide', () => {
      if (currentTab === 'edgeing') {
        try { $('edgeingFrame').contentWindow.BoboEdgeing && $('edgeingFrame').contentWindow.BoboEdgeing.forceStop(); } catch (e) {}
      }
      stopDesktopBeacon();
    });
  }

  async function init() {
    $('studioFrame').addEventListener('load',()=>{
      const doc=$('studioFrame').contentDocument;
      if(!doc)return;
      const style=doc.createElement('link');
      style.rel='stylesheet';style.href='/desktop-assets/studio.css';
      doc.head.append(style);
    });
    bind();
    document.querySelector('[data-tab="studio"]').classList.add('active');
    ensureFrame('studio');
    updateConnPill();
    loadModes();
    loadGameConfigs();
    await pollState();
    setInterval(pollState, 1800);
    // 启动后静默检查桌面版更新：只有发现新版本时才弹窗
    setTimeout(() => { checkForUpdate(true); }, 1400);
    // 每隔一段时间刷新一次「声控台」状态（其自身已有 WebSocket，这里只维护外壳状态徽章）
  }

  window.addEventListener('load', init);
})();
