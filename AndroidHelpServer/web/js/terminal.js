// terminal.js —— 终端标签页：xterm.js 多标签、实时输入输出、resize、会话生命周期

import { h, clear, toast, errorText, debounce, b64ToBytes } from './ui.js';

function reasonText(reason) {
  switch (reason) {
    case 'device_disconnected': return '设备已断开连接';
    case 'device_reconnected': return '设备重新连接，旧会话已清理';
    case 'device_offline': return '设备已离线';
    default: return reason || '';
  }
}

export function createTerminalTab(ctx) {
  const ws = ctx.ws;
  const deviceId = ctx.deviceId;

  let root = null;
  let tabBarEl = null;
  let hostsEl = null;
  let emptyEl = null;
  let newBtn = null;
  let observer = null;

  /** 会话表：key = 'pN'（打开中）或 's<sessionId>'（已建立） */
  const sessions = new Map();
  const byId = new Map();        // sessionId -> session
  const earlyOutput = new Map(); // sessionId -> Uint8Array[]（响应先于输出/会话尚未登记时缓存）
  const earlyExit = new Map();   // sessionId -> exit 事件
  const offs = [];
  let activeKey = null;
  let opening = false;
  let seq = 0;

  const TerminalCtor = window.Terminal;
  const FitAddonCtor = window.FitAddon && window.FitAddon.FitAddon;

  function mount(container) {
    root = container;
    clear(root);
    if (!TerminalCtor || !FitAddonCtor) {
      root.appendChild(h('div', { class: 'empty-state error-text' },
        '终端组件 xterm.js 未加载成功（vendor 文件缺失？），无法使用终端。'));
      return;
    }
    newBtn = h('button', { class: 'btn btn-primary btn-sm', onclick: () => newSession() }, '+ 新建终端');
    tabBarEl = h('div', { class: 'term-tabs' });
    hostsEl = h('div', { class: 'term-hosts' });
    emptyEl = h('div', { class: 'empty-state' },
      h('div', { class: 'empty-title' }, '还没有终端会话'),
      h('div', { class: 'empty-sub' }, '点击上方「+ 新建终端」会在手机上打开一个真实的 PTY shell 会话（支持 top / vim / Ctrl+C / 窗口缩放）。'),
    );
    root.appendChild(h('div', { class: 'term-toolbar' },
      newBtn,
      h('span', { class: 'hint' }, '输入实时发送到设备；Ctrl+C 等控制字符按 xterm 原样发送；会话结束/断线会在终端内提示。'),
    ));
    root.appendChild(tabBarEl);
    root.appendChild(h('div', { class: 'term-wrap' }, hostsEl, emptyEl));

    observer = new ResizeObserver(debounce(() => fitActive(), 120));
    observer.observe(hostsEl);
    window.addEventListener('resize', onWinResize);

    offs.push(ws.on('term.output', onOutput));
    offs.push(ws.on('term.exit', onExit));
    offs.push(ws.on('close', onWsClose));
    offs.push(ws.on('open', onWsOpen));
    updateEmpty();
  }

  const onWinResize = debounce(() => fitActive(), 150);

  function updateEmpty() {
    if (emptyEl) emptyEl.classList.toggle('hidden', sessions.size > 0);
  }

  function bufferEarly(sid, bytes) {
    let arr = earlyOutput.get(sid);
    if (!arr) { arr = []; earlyOutput.set(sid, arr); }
    if (arr.length < 400) arr.push(bytes);
  }

  function onOutput(ev) {
    if (!ev || ev.deviceId !== deviceId) return;
    let bytes;
    try { bytes = b64ToBytes(ev.data); } catch (e) { return; }
    const s = byId.get(ev.sessionId);
    if (s) {
      try { s.term.write(bytes); } catch (e) { /* ignore */ }
    } else {
      bufferEarly(ev.sessionId, bytes);
    }
  }

  function onExit(ev) {
    if (!ev || ev.deviceId !== deviceId) return;
    const s = byId.get(ev.sessionId);
    if (!s) {
      earlyExit.set(ev.sessionId, ev);
      return;
    }
    markClosed(s, ev.exitCode, ev.signal, ev.reason);
  }

  function onWsClose() {
    for (const s of sessions.values()) {
      if (s.closed) continue;
      s.closed = true;
      s.closedReason = 'ws_closed';
      writeNotice(s.term, '\r\n\x1b[31m[控制台连接已断开，此终端会话已失效；重连后请点击「+ 新建终端」]\x1b[0m\r\n');
      updateTab(s);
    }
  }

  function onWsOpen() {
    let hasClosed = false;
    for (const s of sessions.values()) if (s.closed) hasClosed = true;
    if (hasClosed) toast('控制台已重新连接，旧终端会话已失效，请点击「+ 新建终端」', 'info');
  }

  function writeNotice(term, text) {
    try { term.write(text); } catch (e) { /* ignore */ }
  }

  function markClosed(s, exitCode, signal, reason) {
    if (s.closed) return;
    s.closed = true;
    s.closedReason = reason || 'exit';
    const extra = reason && reason !== 'exit' ? ` · ${reasonText(reason)}` : '';
    writeNotice(s.term,
      `\r\n\r\n\x1b[33m[会话已结束 exitCode=${exitCode} signal=${signal}${extra}]\x1b[0m\r\n`);
    updateTab(s);
  }

  function updateTab(s) {
    if (!s.tabEl) return;
    s.tabEl.classList.toggle('closed', s.closed);
    s.dotEl.textContent = s.closed ? '○' : '●';
    s.dotEl.classList.toggle('dot-closed', s.closed);
    s.dotEl.classList.toggle('dot-open', !s.closed);
  }

  function fitSession(s) {
    if (!s || !s.host || s.host.style.display === 'none') return;
    let cols, rows;
    try {
      s.fit.fit();
      cols = s.term.cols;
      rows = s.term.rows;
    } catch (e) {
      return; // xterm 在尺寸为 0 时可能抛错，忽略
    }
    if (s.id !== null && !s.closed && (cols !== s.lastCols || rows !== s.lastRows)) {
      const prevCols = s.lastCols;
      s.lastCols = cols;
      s.lastRows = rows;
      if (prevCols > 0) {
        ws.req(deviceId, 'terminal.resize', { sessionId: s.id, cols, rows }, { timeoutMs: 10000 }).catch(() => {});
      }
    }
  }

  function fitActive() {
    if (activeKey !== null) fitSession(sessions.get(activeKey));
  }

  function activate(key) {
    activeKey = key;
    for (const [k, s] of sessions) {
      const on = k === key;
      s.host.style.display = on ? 'block' : 'none';
      s.tabEl.classList.toggle('active', on);
    }
    const s = sessions.get(key);
    if (s) {
      requestAnimationFrame(() => {
        fitSession(s);
        try { s.term.focus(); } catch (e) { /* ignore */ }
      });
    }
  }

  function closeSession(key, { sendClose = true } = {}) {
    const s = sessions.get(key);
    if (!s) return;
    sessions.delete(key);
    if (s.id !== null) {
      byId.delete(s.id);
      earlyOutput.delete(s.id);
      earlyExit.delete(s.id);
      if (sendClose && !s.closed && ws.isOpen()) {
        ws.req(deviceId, 'terminal.close', { sessionId: s.id }, { timeoutMs: 15000 }).catch(() => {});
      }
    }
    try { s.onDataDisp.dispose(); } catch (e) { /* ignore */ }
    try { s.term.dispose(); } catch (e) { /* ignore */ }
    s.host.remove();
    s.tabEl.remove();
    if (activeKey === key) {
      activeKey = null;
      const first = sessions.keys().next();
      if (!first.done) activate(first.value);
    }
    updateEmpty();
  }

  async function newSession() {
    if (opening) return;
    if (!ws.isOpen()) { toast('控制台连接已断开，请等待重连后再试', 'error'); return; }
    opening = true;
    if (newBtn) newBtn.disabled = true;
    const key = `p${++seq}`;

    const host = h('div', { class: 'term-host' });
    hostsEl.appendChild(host);
    const term = new TerminalCtor({
      fontFamily: 'Consolas, "Cascadia Mono", "Courier New", "Microsoft YaHei", monospace',
      fontSize: 14,
      cursorBlink: true,
      scrollback: 5000,
      theme: {
        background: '#0b1220', foreground: '#dbe4f0', cursor: '#60a5fa', cursorAccent: '#0b1220',
        selectionBackground: '#334155', black: '#0b1220', brightBlack: '#64748b',
      },
    });
    const fit = new FitAddonCtor();
    term.loadAddon(fit);
    term.open(host);

    const dotEl = h('span', { class: 'term-dot dot-open' }, '●');
    const titleEl = h('span', { class: 'term-tab-title' }, '新终端…');
    const closeBtn = h('button', { class: 'term-tab-close', title: '关闭会话', onclick: (e) => { e.stopPropagation(); closeSession(key); } }, '×');
    const tabEl = h('div', { class: 'term-tab', onclick: () => activate(key) }, dotEl, titleEl, closeBtn);
    tabBarEl.appendChild(tabEl);

    const s = {
      key, id: null, term, fit, host, tabEl, dotEl, titleEl, closed: false, closedReason: '',
      lastCols: 0, lastRows: 0, inputQueue: [], onDataDisp: null,
    };
    sessions.set(key, s);
    updateEmpty();

    s.onDataDisp = term.onData((data) => {
      const bytes = new TextEncoder().encode(data);
      if (s.id !== null) {
        if (!s.closed) ws.termInput(deviceId, s.id, bytes);
      } else if (s.inputQueue.length < 500) {
        s.inputQueue.push(bytes);
      }
    });

    activate(key);
    await new Promise((r) => requestAnimationFrame(r));
    try { fit.fit(); } catch (e) { /* ignore */ }
    const cols = term.cols || 80;
    const rows = term.rows || 24;

    try {
      const res = await ws.req(deviceId, 'terminal.open', { cols, rows, shell: 'sh' }, { timeoutMs: 26000 });
      const sid = Number(res && res.sessionId);
      if (!sid) throw new Error('设备返回的 sessionId 非法');
      s.id = sid;
      byId.set(sid, s);
      s.titleEl.textContent = `终端 #${sid}`;
      s.lastCols = Number(res.cols) || cols;
      s.lastRows = Number(res.rows) || rows;
      writeNotice(term, `\x1b[36m已连接到 ${res.shell || 'sh'}（session #${sid}，${s.lastCols}x${s.lastRows}，权限：${res.privilegeMode || 'unknown'}）\x1b[0m\r\n`);
      const queued = s.inputQueue;
      s.inputQueue = [];
      for (const bytes of queued) ws.termInput(deviceId, sid, bytes);
      const buf = earlyOutput.get(sid);
      if (buf) {
        earlyOutput.delete(sid);
        for (const b of buf) { try { term.write(b); } catch (e) { /* ignore */ } }
      }
      const ex = earlyExit.get(sid);
      if (ex) {
        earlyExit.delete(sid);
        markClosed(s, ex.exitCode, ex.signal, ex.reason);
      }
      updateTab(s);
      activate(key);
    } catch (e) {
      closeSession(key, { sendClose: false });
      toast(`打开终端失败：${errorText(e)}`, 'error');
    } finally {
      opening = false;
      if (newBtn) newBtn.disabled = false;
    }
  }

  function onShow() { requestAnimationFrame(() => fitActive()); }
  function onHide() { /* 切换标签页时保持会话运行 */ }
  function unmount() {
    for (const off of offs) { try { off(); } catch (e) { /* ignore */ } }
    offs.length = 0;
    if (observer) { observer.disconnect(); observer = null; }
    window.removeEventListener('resize', onWinResize);
    for (const key of Array.from(sessions.keys())) closeSession(key);
    clear(root);
    root = null;
  }

  return { mount, onShow, onHide, unmount };
}