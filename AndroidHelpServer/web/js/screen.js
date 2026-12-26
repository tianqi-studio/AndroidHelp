// screen.js —— 屏幕 / 操控标签页：WebCodecs 解码 H.264 + 鼠标/键盘/快捷键操控

import { h, clear, toast, errorText, modal, clamp01, round4 } from './ui.js';

const KEY_MAP = {
  Enter: 'enter', Backspace: 'backspace', Delete: 'delete', Escape: 'back',
  Tab: 'tab', ArrowUp: 'dpad_up', ArrowDown: 'dpad_down', ArrowLeft: 'dpad_left', ArrowRight: 'dpad_right',
  Home: 'home',
};

export function createScreenTab(ctx) {
  const ws = ctx.ws;
  const deviceId = ctx.deviceId;
  const supportsWebCodecs = typeof window.VideoDecoder === 'function';

  let root = null, canvas = null, ctx2d = null, stageEl = null, overlayEl = null, overlayTextEl = null;
  let stateBadgeEl = null, resEl = null, statsEl = null;
  let startBtn = null, stopBtn = null, keyBtn = null, fullBtn = null;
  let qualitySel = null, bitrateSel = null, fpsSel = null;
  let textInput = null, sendTextBtn = null, keyCaptureBox = null;

  let visible = false;
  let subscribed = false;
  let deviceOnline = true;
  let screenState = { running: false, subscribers: 0 };
  let lastStopText = '';
  let busyStart = false;

  let decoder = null;
  let configBytes = null;
  let codecString = 'avc1.42E01E';
  let frames = 0;
  let lastFrameAt = 0;
  let decodeErrors = 0;
  let tickTimer = null;
  let drag = null;
  let lastWheelAt = 0;
  let typeBuf = '';
  let typeTimer = null;
  let lastInputToastAt = 0;
  let lastInputToastMsg = '';
  const offs = [];

  function mount(container) {
    root = container;
    clear(root);

    qualitySel = h('select', { class: 'input input-sm', title: '画质（短边上限）' },
      h('option', { value: '720p' }, '720p'), h('option', { value: '1080p' }, '1080p'), h('option', { value: 'original' }, '原画'));
    bitrateSel = h('select', { class: 'input input-sm', title: '码率' },
      h('option', { value: '2000000' }, '2 Mbps'), h('option', { value: '4000000', selected: true }, '4 Mbps'), h('option', { value: '8000000' }, '8 Mbps'));
    fpsSel = h('select', { class: 'input input-sm', title: '帧率' },
      h('option', { value: '15' }, '15 fps'), h('option', { value: '30', selected: true }, '30 fps'), h('option', { value: '60' }, '60 fps'));
    startBtn = h('button', { class: 'btn btn-primary btn-sm', onclick: () => startStream() }, '开始投屏');
    stopBtn = h('button', { class: 'btn btn-sm', onclick: () => stopStream() }, '停止投屏');
    keyBtn = h('button', { class: 'btn btn-sm', onclick: () => requestKeyframe() }, '请求关键帧');
    fullBtn = h('button', { class: 'btn btn-sm', onclick: () => toggleFullscreen() }, '全屏');

    stateBadgeEl = h('span', { class: 'badge badge-gray' }, '未推流');
    resEl = h('span', { class: 'mono' }, '—');
    statsEl = h('span', { class: 'muted' }, '已接收 0 帧');

    overlayTextEl = h('div', { class: 'screen-overlay-text' }, '');
    overlayEl = h('div', { class: 'screen-overlay' }, overlayTextEl);

    canvas = h('canvas', { class: 'screen-canvas', tabindex: '0' });
    ctx2d = canvas.getContext('2d', { alpha: false, desynchronized: true });
    stageEl = h('div', { class: 'screen-stage' }, canvas, overlayEl);

    const shortcuts = [
      ['返回', 'back'], ['Home', 'home'], ['多任务', 'recents'], ['电源', 'power'],
      ['音量+', 'volume_up'], ['音量−', 'volume_down'], ['休眠', 'sleep'], ['唤醒', 'wakeup'],
    ].map(([label, key]) => h('button', { class: 'btn btn-sm btn-soft', title: `input.key → ${key}`, onclick: () => sendKey(key) }, label));

    textInput = h('input', {
      class: 'input input-sm', type: 'text', placeholder: '要输入的文字（仅 ASCII 可见字符，如 hello world）',
      onkeydown: (e) => { if (e.key === 'Enter') { e.preventDefault(); sendTextFromInput(); } },
    });
    sendTextBtn = h('button', { class: 'btn btn-sm', onclick: () => sendTextFromInput() }, '发送文本');
    keyCaptureBox = h('input', { type: 'checkbox' });

    root.appendChild(h('div', { class: 'screen-toolbar' },
      h('label', { class: 'inline-field' }, h('span', null, '画质'), qualitySel),
      h('label', { class: 'inline-field' }, h('span', null, '码率'), bitrateSel),
      h('label', { class: 'inline-field' }, h('span', null, '帧率'), fpsSel),
      startBtn, stopBtn, keyBtn, fullBtn,
    ));
    root.appendChild(h('div', { class: 'screen-statusbar' },
      h('span', { class: 'inline-field' }, h('span', { class: 'muted' }, '状态'), stateBadgeEl),
      h('span', { class: 'inline-field' }, h('span', { class: 'muted' }, '分辨率/参数'), resEl),
      statsEl,
    ));
    root.appendChild(stageEl);
    root.appendChild(h('div', { class: 'screen-controls' },
      h('div', { class: 'control-group' },
        h('div', { class: 'control-title' }, '快捷键'),
        h('div', { class: 'btn-row' }, shortcuts),
      ),
      h('div', { class: 'control-group' },
        h('div', { class: 'control-title' }, '文本输入（仅 ASCII）'),
        h('div', { class: 'btn-row' }, textInput, sendTextBtn),
        h('div', { class: 'hint' }, '仅支持 ASCII 可见字符（0x20~0x7E）。中文 / emoji 会被设备拒绝（E_UNSUPPORTED_TEXT），这是 Android input text 的平台限制。'),
      ),
      h('div', { class: 'control-group' },
        h('div', { class: 'control-title' }, '鼠标与键盘'),
        h('label', { class: 'checkbox-label' }, keyCaptureBox, ' 键盘直接操控（先点一下画面获取焦点：字母/数字=文本，Enter/Backspace/方向键/Esc 等=按键，组合键保留给浏览器）'),
        h('div', { class: 'hint' }, '鼠标：左键点击=点击；按住拖动=滑动（按下→移动→抬起）；滚轮=上下滑动；右键=返回。坐标按画面像素自动换算为 0~1 归一化坐标。'),
      ),
      h('div', { class: 'hint warn-text' }, '提示：手机息屏时不会产生新的画面帧，需先点「唤醒」；Android 14+ 每次投屏授权只能使用一次，停止后需要到手机 App 权限页重新点「授权投屏」。'),
    ));

    // 事件绑定
    canvas.addEventListener('contextmenu', (e) => { e.preventDefault(); sendKey('back'); });
    canvas.addEventListener('pointerdown', onPointerDown);
    canvas.addEventListener('pointermove', onPointerMove);
    canvas.addEventListener('pointerup', onPointerUp);
    canvas.addEventListener('pointercancel', onPointerUp);
    canvas.addEventListener('wheel', onWheel, { passive: false });
    canvas.addEventListener('keydown', onCanvasKeyDown);

    offs.push(ws.on('watch', (ev) => {
      if (!ev || ev.deviceId !== deviceId) return;
      if (ev.device) deviceOnline = ev.device.online !== false;
      if (ev.screenState) screenState = ev.screenState;
      updateUi();
    }));
    offs.push(ws.on('screen.state', (ev) => {
      if (!ev || ev.deviceId !== deviceId) return;
      screenState = ev.state || { running: false, subscribers: 0 };
      if (!screenState.running) {
        closeDecoder();
      }
      updateUi();
    }));
    offs.push(ws.on('screen.config', (ev) => {
      if (!ev || ev.deviceId !== deviceId) return;
      // 旋转/分辨率变化：设备会重建编码管线并重新发送 SPS/PPS 与关键帧
      closeDecoder();
      setOverlay(`屏幕已旋转/尺寸变化：${ev.width}×${ev.height} rotation=${ev.rotation}，等待新的编码配置与关键帧…`);
      updateUi(false);
    }));
    offs.push(ws.on('screen.stopped', (ev) => {
      if (!ev || ev.deviceId !== deviceId) return;
      closeDecoder();
      frames = 0;
      lastFrameAt = 0;
      let text;
      switch (ev.reason) {
        case 'requested': text = '投屏已停止'; break;
        case 'user': text = '手机端已停止投屏（系统弹窗或通知栏「停止投屏」）'; break;
        case 'error': text = '投屏异常结束：' + (ev.message || '编码器错误'); break;
        case 'disconnected': text = '设备已断开连接，投屏结束'; break;
        default: text = '投屏已结束（' + (ev.reason || '未知原因') + '）' + (ev.message ? '：' + ev.message : '');
      }
      lastStopText = text;
      if (screenState) { screenState.running = false; screenState.subscribers = screenState.subscribers || 0; }
      updateUi(false);
      if (ev.reason !== 'requested') toast(text, ev.reason === 'error' ? 'error' : 'info');
    }));
    offs.push(ws.on('screen.binary', onBinary));
    offs.push(ws.on('input.error', (ev) => {
      if (!ev || ev.deviceId !== deviceId) return;
      const msg = `输入注入失败（${ev.action}）：${ev.message || ev.code}`;
      notifyInputIssue(msg);
    }));
    offs.push(ws.on('close', () => {
      closeDecoder();
      subscribed = false;
      frames = 0; lastFrameAt = 0;
      setOverlay('控制台连接已断开，投屏已中断；重连后请重新观看或开始投屏。');
      updateUi(false);
    }));
    offs.push(ws.on('open', () => {
      if (visible && !subscribed) {
        ws.screenSubscribe(deviceId);
        subscribed = true;
        setOverlay('已重新连接，正在重新订阅投屏…');
      }
    }));
    offs.push(ws.on('device.offline', (ev) => {
      if (ev && ev.deviceId === deviceId) {
        deviceOnline = false;
        screenState = { running: false, subscribers: 0 };
        closeDecoder();
        updateUi();
      }
    }));
    offs.push(ws.on('device', (ev) => {
      if (ev && ev.device && ev.device.id === deviceId) {
        deviceOnline = ev.device.online !== false;
        updateUi();
      }
    }));

    tickTimer = setInterval(() => { if (visible) updateUi(); }, 1000);
    updateUi();
  }

  // ------------------------------------------------------------------
  // 状态与界面
  // ------------------------------------------------------------------

  function setOverlay(text) {
    // text 为空表示隐藏遮罩
    if (!overlayEl) return;
    if (text) {
      overlayTextEl.textContent = text;
      overlayEl.classList.remove('hidden');
    } else {
      overlayEl.classList.add('hidden');
    }
  }

  function updateUi(applyOverlay = true) {
    if (!root) return;
    const running = !!(screenState && screenState.running);
    if (stateBadgeEl) {
      stateBadgeEl.textContent = running ? '推流中' : '未推流';
      stateBadgeEl.className = 'badge ' + (running ? 'badge-green' : 'badge-gray');
    }
    if (resEl) {
      if (running) {
        resEl.textContent = `${screenState.width || '?'}×${screenState.height || '?'} · ${(screenState.rotation || 0) * 90}° · ${Math.round((screenState.bitRate || 0) / 1000)} kbps · ${screenState.frameRate || '?'} fps`;
      } else {
        resEl.textContent = '—';
      }
    }
    if (statsEl) {
      const age = lastFrameAt ? `${((Date.now() - lastFrameAt) / 1000).toFixed(1)} 秒前` : '无';
      statsEl.textContent = `已接收 ${frames} 帧 · 最新帧：${age}${decodeErrors ? ` · 解码错误 ${decodeErrors}` : ''}`;
    }
    if (startBtn) startBtn.disabled = running || busyStart || !supportsWebCodecs;
    if (stopBtn) stopBtn.disabled = !running;
    if (keyBtn) keyBtn.disabled = !running;
    if (!applyOverlay) return;

    if (!supportsWebCodecs) {
      setOverlay('当前浏览器不支持 WebCodecs（VideoDecoder），无法在页面上解码播放投屏。请使用桌面版 Chrome / Edge（88+）打开本控制台。');
      return;
    }
    if (!deviceOnline) {
      setOverlay('设备已离线');
      return;
    }
    if (lastStopText && !running) {
      setOverlay(lastStopText);
      return;
    }
    if (!running) {
      setOverlay('未在推流：选择画质/码率/帧率后点击「开始投屏」。\n手机端需先在 App「权限」页点击「授权投屏」。');
      return;
    }
    if (!ws.isOpen()) {
      setOverlay('控制台连接已断开，投屏已中断；正在重连…');
      return;
    }
    if (lastFrameAt && Date.now() - lastFrameAt < 1600) {
      setOverlay('');
      return;
    }
    if (frames > 0) {
      setOverlay('等待新画面…（手机息屏时不会产生新帧，可点「唤醒」；也可点「请求关键帧」）');
    } else {
      setOverlay('等待画面…（若手机息屏请先点「唤醒」；如长时间无画面可点「请求关键帧」）');
    }
  }

  // ------------------------------------------------------------------
  // WebCodecs 解码
  // ------------------------------------------------------------------

  function findSPS(cfg) {
    for (let i = 0; i + 4 < cfg.length; i++) {
      let scLen = 0;
      if (cfg[i] === 0 && cfg[i + 1] === 0 && cfg[i + 2] === 1) scLen = 3;
      else if (cfg[i] === 0 && cfg[i + 1] === 0 && cfg[i + 2] === 0 && cfg[i + 3] === 1) scLen = 4;
      if (!scLen) continue;
      const nal = i + scLen;
      if (nal + 3 >= cfg.length) break;
      const nalType = cfg[nal] & 0x1f;
      if (nalType === 7) return { profile: cfg[nal + 1], compat: cfg[nal + 2], level: cfg[nal + 3] };
      i = nal;
    }
    return null;
  }

  function parseCodecString(cfg) {
    const sps = findSPS(cfg);
    const hex = (n) => n.toString(16).padStart(2, '0');
    if (!sps) return 'avc1.42E01E';
    return `avc1.${hex(sps.profile)}${hex(sps.compat)}${hex(sps.level)}`;
  }

  function closeDecoder() {
    if (decoder) {
      try { if (decoder.state !== 'closed') decoder.close(); } catch (e) { /* ignore */ }
      decoder = null;
    }
    configBytes = null;
  }

  function configureDecoder(cfg) {
    if (!supportsWebCodecs) return;
    configBytes = cfg;
    codecString = parseCodecString(cfg);
    if (decoder) {
      try { decoder.close(); } catch (e) { /* ignore */ }
      decoder = null;
    }
    try {
      const dec = new VideoDecoder({
        output: (frame) => {
          try { drawFrame(frame); } finally { try { frame.close(); } catch (e) { /* ignore */ } }
        },
        error: (e) => {
          decodeErrors++;
          console.warn('[screen] VideoDecoder error', e);
          closeDecoder();
          setOverlay('视频解码出错：' + (e && e.message ? e.message : e) + '（可点「请求关键帧」或重新开始投屏）');
        },
      });
      dec.configure({ codec: codecString, avc: { format: 'annexb' }, optimizeForLatency: true });
      decoder = dec;
    } catch (e) {
      decoder = null;
      decodeErrors++;
      console.warn('[screen] configure failed', e);
      setOverlay('解码器初始化失败：' + (e && e.message ? e.message : e) + '（codec=' + codecString + '）');
    }
  }

  function drawFrame(frame) {
    if (!canvas || !ctx2d) return;
    const w = frame.displayWidth || frame.codedWidth;
    const h = frame.displayHeight || frame.codedHeight;
    if (!w || !h) return;
    if (canvas.width !== w || canvas.height !== h) {
      canvas.width = w;
      canvas.height = h;
    }
    try {
      ctx2d.drawImage(frame, 0, 0, w, h);
    } catch (e) { return; }
    frames++;
    lastFrameAt = Date.now();
    if (overlayEl && !overlayEl.classList.contains('hidden')) setOverlay('');
  }

  function handleFramePacket(flags, ptsUs, au) {
    if (!decoder || decoder.state !== 'configured') return;
    const key = (flags & 0x01) !== 0;
    // 解码队列积压时丢弃非关键帧，避免延迟越堆越大
    if (!key && decoder.decodeQueueSize > 30) return;
    let data = au;
    if (key && configBytes && configBytes.length) {
      data = new Uint8Array(configBytes.length + au.length);
      data.set(configBytes, 0);
      data.set(au, configBytes.length);
    }
    try {
      decoder.decode(new EncodedVideoChunk({
        type: key ? 'key' : 'delta',
        timestamp: Math.max(0, Number(ptsUs) || 0),
        data,
      }));
    } catch (e) {
      decodeErrors++;
      if (decodeErrors <= 3) console.warn('[screen] decode failed', e);
    }
  }

  function onBinary(buf) {
    if (!subscribed) return;
    if (!(buf instanceof ArrayBuffer) || buf.byteLength < 9) return;
    const dv = new DataView(buf);
    const kind = dv.getUint8(0);
    if (kind === 1) {
      // 配置帧：SPS/PPS
      const streamId = dv.getUint32(1);
      const len = dv.getUint32(5);
      if (9 + len > buf.byteLength) return;
      if (screenState && screenState.streamId && streamId !== screenState.streamId) return;
      const cfg = new Uint8Array(buf.slice(9, 9 + len));
      configureDecoder(cfg);
      if (frames === 0) setOverlay('已收到编码配置（SPS/PPS），等待关键帧…');
    } else if (kind === 2) {
      // 视频帧
      if (buf.byteLength < 18) return;
      const streamId = dv.getUint32(1);
      if (screenState && screenState.streamId && streamId !== screenState.streamId) return;
      const flags = dv.getUint8(5);
      const ptsUs = dv.getBigInt64(6);
      const len = dv.getUint32(14);
      if (18 + len > buf.byteLength) return;
      const au = new Uint8Array(buf.slice(18, 18 + len));
      handleFramePacket(flags, ptsUs, au);
    }
  }

  // ------------------------------------------------------------------
  // 投屏控制
  // ------------------------------------------------------------------

  async function startStream() {
    if (busyStart) return;
    if (!supportsWebCodecs) {
      toast('当前浏览器不支持 WebCodecs，请使用桌面版 Chrome / Edge', 'error');
      return;
    }
    if (!ws.isOpen()) { toast('控制台连接已断开，请等待重连后再试', 'error'); return; }
    busyStart = true;
    lastStopText = '';
    startBtn.disabled = true;
    // 先清掉旧解码器（新流的 SPS/PPS 可能在响应返回前就已到达）
    closeDecoder();
    frames = 0; lastFrameAt = 0; decodeErrors = 0;
    try {
      const payload = {
        scale: qualitySel.value,
        bitRate: Number(bitrateSel.value),
        frameRate: Number(fpsSel.value),
      };
      const res = await ws.req(deviceId, 'screen.start', payload, { timeoutMs: 32000 });
      screenState = {
        running: true, streamId: res.streamId, width: res.width, height: res.height,
        bitRate: res.bitRate, frameRate: res.frameRate, rotation: res.rotation, subscribers: 1,
      };
      if (!lastFrameAt) {
        setOverlay('投屏已开始（' + res.width + '×' + res.height + '），等待编码配置与关键帧…');
      }
      toast(`投屏已开始：${res.width}×${res.height} @${res.frameRate}fps`, 'success');
      if (visible && !subscribed) {
        ws.screenSubscribe(deviceId);
        subscribed = true;
      }
    } catch (e) {
      if (e && e.code === 'E_SCREEN_PERMISSION_REQUIRED') {
        const msg = '手机端尚未授权投屏，或授权令牌已失效（Android 14+ 每次授权只能投屏一次）。\n\n请解锁手机，在 AndroidHelp App 的「权限」页点击「授权投屏」，并在系统弹窗中允许后，再回到这里点击「开始投屏」。';
        lastStopText = '需要手机端授权投屏：请到手机 App「权限」页点击「授权投屏」后重试';
        modal({ title: '需要手机端重新授权投屏', body: h('div', { class: 'modal-message pre-line' }, msg), hideCancel: true, confirmText: '知道了' });
      } else if (e && e.code === 'E_SCREEN_ALREADY_RUNNING') {
        toast('手机端已有投屏会话进行中', 'info');
        if (visible && !subscribed) { ws.screenSubscribe(deviceId); subscribed = true; }
      } else {
        toast('开始投屏失败：' + errorText(e), 'error');
      }
    } finally {
      busyStart = false;
      updateUi();
    }
  }

  async function stopStream() {
    if (!ws.isOpen()) { toast('控制台连接已断开', 'error'); return; }
    stopBtn.disabled = true;
    try {
      const payload = {};
      if (screenState && screenState.streamId) payload.streamId = screenState.streamId;
      await ws.req(deviceId, 'screen.stop', payload, { timeoutMs: 25000 });
      toast('已请求停止投屏', 'info');
    } catch (e) {
      toast('停止投屏失败：' + errorText(e), 'error');
    } finally {
      updateUi();
    }
  }

  async function requestKeyframe() {
    if (!ws.isOpen()) { toast('控制台连接已断开', 'error'); return; }
    if (!screenState || !screenState.running) { toast('当前没有进行中的投屏', 'info'); return; }
    try {
      await ws.req(deviceId, 'screen.keyframe', { streamId: screenState.streamId }, { timeoutMs: 10000 });
    } catch (e) {
      toast('请求关键帧失败：' + errorText(e), 'error');
    }
  }

  function toggleFullscreen() {
    const el = stageEl || canvas;
    if (!el) return;
    try {
      if (document.fullscreenElement) document.exitFullscreen();
      else if (el.requestFullscreen) el.requestFullscreen().catch(() => toast('进入全屏失败', 'error'));
    } catch (e) { /* ignore */ }
  }

  // ------------------------------------------------------------------
  // 操控：坐标换算 / 触控 / 按键 / 文本
  // ------------------------------------------------------------------

  function pos(e) {
    const rect = canvas.getBoundingClientRect();
    const x = clamp01((e.clientX - rect.left) / Math.max(1, rect.width));
    const y = clamp01((e.clientY - rect.top) / Math.max(1, rect.height));
    return { x, y };
  }

  function notifyInputIssue(msg) {
    const now = Date.now();
    if (msg === lastInputToastMsg && now - lastInputToastAt < 2500) return;
    lastInputToastAt = now;
    lastInputToastMsg = msg;
    toast(msg, 'error');
  }

  function inputReject(err) {
    notifyInputIssue('操控指令失败：' + errorText(err));
  }

  function sendTouch(action, x, y) {
    return ws.req(deviceId, 'input.touch', { action, x: round4(x), y: round4(y) }, { timeoutMs: 8000 });
  }

  function sendKey(key) {
    if (!ws.isOpen()) { toast('控制台连接已断开', 'error'); return; }
    ws.req(deviceId, 'input.key', { key }, { timeoutMs: 15000 }).catch(inputReject);
  }

  function sendText(text) {
    if (!text) return;
    if (!ws.isOpen()) { toast('控制台连接已断开', 'error'); return; }
    ws.req(deviceId, 'input.text', { text }, { timeoutMs: 15000 }).catch(inputReject);
  }

  function sendTextFromInput() {
    const text = textInput.value;
    if (!text) { toast('请输入要发送的文本', 'info'); return; }
    for (const ch of text) {
      const code = ch.codePointAt(0);
      if (code < 0x20 || code > 0x7e) {
        toast('仅支持 ASCII 可见字符（0x20~0x7E），中文/emoji 等无法通过 input text 输入', 'error');
        return;
      }
    }
    sendText(text);
    textInput.value = '';
  }

  function queueChar(ch) {
    typeBuf += ch;
    if (typeTimer) return;
    typeTimer = setTimeout(() => {
      typeTimer = null;
      const text = typeBuf;
      typeBuf = '';
      if (text) sendText(text);
    }, 90);
  }

  function onPointerDown(e) {
    if (e.button !== 0) return;
    if (!ws.isOpen()) { toast('控制台连接已断开', 'error'); return; }
    e.preventDefault();
    try { canvas.setPointerCapture(e.pointerId); } catch (err) { /* ignore */ }
    try { canvas.focus({ preventScroll: true }); } catch (err) { /* ignore */ }
    const p = pos(e);
    drag = { id: e.pointerId, pending: null, timer: null, lastSentAt: 0 };
    sendTouch('down', p.x, p.y).catch(inputReject);
  }

  function flushMove() {
    if (!drag || !drag.pending) return;
    const p = drag.pending;
    drag.pending = null;
    drag.lastSentAt = performance.now();
    sendTouch('move', p.x, p.y).catch(() => {}); // move 失败不重复弹窗
  }

  function onPointerMove(e) {
    if (!drag || e.pointerId !== drag.id) return;
    e.preventDefault();
    drag.pending = pos(e);
    const wait = Math.max(0, 45 - (performance.now() - drag.lastSentAt));
    if (wait <= 0) {
      if (drag.timer) { clearTimeout(drag.timer); drag.timer = null; }
      flushMove();
    } else if (!drag.timer) {
      drag.timer = setTimeout(() => {
        if (!drag) return;
        drag.timer = null;
        flushMove();
      }, wait);
    }
  }

  function onPointerUp(e) {
    if (!drag || e.pointerId !== drag.id) return;
    const d = drag;
    drag = null;
    if (d.timer) clearTimeout(d.timer);
    if (d.pending) {
      const p = d.pending;
      d.pending = null;
      sendTouch('move', p.x, p.y).catch(() => {});
    }
    const p = pos(e);
    sendTouch('up', p.x, p.y).catch(() => {});
  }

  function onWheel(e) {
    if (!ws.isOpen()) return;
    e.preventDefault();
    const now = performance.now();
    if (now - lastWheelAt < 260) return;
    lastWheelAt = now;
    // 向下滚动 → 手指向上滑（内容向下滚动）
    const up = e.deltaY > 0;
    const y1 = up ? 0.68 : 0.32;
    const y2 = up ? 0.32 : 0.68;
    ws.req(deviceId, 'input.swipe', { x1: 0.5, y1, x2: 0.5, y2, durationMs: 260 }, { timeoutMs: 20000 }).catch(inputReject);
  }

  function onCanvasKeyDown(e) {
    if (!keyCaptureBox || !keyCaptureBox.checked) return;
    if (e.ctrlKey || e.metaKey || e.altKey) return; // 组合键保留给浏览器
    const mapped = KEY_MAP[e.key];
    if (mapped) {
      e.preventDefault();
      sendKey(mapped);
      return;
    }
    if (e.key === ' ') {
      e.preventDefault();
      queueChar(' ');
      return;
    }
    if (e.key.length === 1) {
      const code = e.key.charCodeAt(0);
      if (code >= 0x20 && code <= 0x7e) {
        e.preventDefault();
        queueChar(e.key);
      }
    }
  }

  // ------------------------------------------------------------------
  // 生命周期
  // ------------------------------------------------------------------

  function onShow() {
    visible = true;
    const d = ctx.getDevice && ctx.getDevice();
    if (d) {
      deviceOnline = d.online !== false;
      if (d.screenState) screenState = d.screenState;
    }
    if (ws.isOpen() && !subscribed) {
      ws.screenSubscribe(deviceId);
      subscribed = true;
    }
    updateUi();
  }

  function onHide() {
    visible = false;
    if (subscribed) {
      ws.screenUnsubscribe(deviceId);
      subscribed = false;
    }
    closeDecoder();
    if (drag) { drag = null; }
  }

  function unmount() {
    visible = false;
    for (const off of offs) { try { off(); } catch (e) { /* ignore */ } }
    offs.length = 0;
    if (subscribed) {
      ws.screenUnsubscribe(deviceId);
      subscribed = false;
    }
    closeDecoder();
    if (tickTimer) { clearInterval(tickTimer); tickTimer = null; }
    if (typeTimer) { clearTimeout(typeTimer); typeTimer = null; }
    if (drag && drag.timer) clearTimeout(drag.timer);
    drag = null;
    clear(root);
    root = null;
  }

  return { mount, onShow, onHide, unmount };
}