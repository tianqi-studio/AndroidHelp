// app.js —— 控制台主入口：初始化/登录、设备列表、hash 路由、设备页标签容器与 WebSocket 事件接线

import * as api from './api.js';
import { ConsoleWS } from './ws.js';
import { h, clear, toast, errorText, formatRelative, formatTime, privilegeBadge } from './ui.js';
import { createTerminalTab } from './terminal.js';
import { createScreenTab } from './screen.js';
import { createFilesTab } from './files.js';
import { createAppsTab } from './apps.js';
import { createStatusTab } from './status.js';
import { createSettingsView } from './settings.js';
import { createLogsView } from './logs.js';

const appEl = document.getElementById('app');

const DEVICE_TABS = [
  { id: 'terminal', label: '终端', create: createTerminalTab },
  { id: 'screen', label: '屏幕 / 操控', create: createScreenTab },
  { id: 'files', label: '文件', create: createFilesTab },
  { id: 'apps', label: '应用', create: createAppsTab },
  { id: 'status', label: '状态', create: createStatusTab },
];

const S = {
  ws: null,
  devices: new Map(),
  me: null,
  info: null,
  shell: null,
  deviceListEl: null,
  connBanner: null,
  mainContent: null,
  navLogs: null,
  navSettings: null,
  current: null, // {type:'device',...} | {type:'welcome'} | {type:'page', cleanup}
  wsHadDisconnect: false,
  booted: false,
};

// ---------------------------------------------------------------------------
// 启动 / 鉴权视图
// ---------------------------------------------------------------------------

async function boot() {
  appEl.innerHTML = '';
  appEl.appendChild(h('div', { class: 'boot-screen' }, '正在连接 AndroidHelp 服务端…'));
  let st;
  try {
    st = await api.getStatus();
  } catch (e) {
    renderFatal('无法连接服务端：' + errorText(e));
    return;
  }
  if (!st.initialized) {
    renderInitView();
    return;
  }
  try {
    await api.getMe();
  } catch (e) {
    if (e && e.status === 401) { renderLoginView(); return; }
    renderFatal(errorText(e));
    return;
  }
  await enterConsole();
}

function renderFatal(msg) {
  clear(appEl);
  appEl.appendChild(h('div', { class: 'boot-screen' },
    h('div', { class: 'error-text', style: { marginBottom: '12px' } }, msg),
    h('button', { class: 'btn btn-primary', onclick: () => boot() }, '重试'),
  ));
}

function authShell(children) {
  clear(appEl);
  const card = h('div', { class: 'auth-card' },
    h('div', { class: 'auth-brand' },
      h('div', { class: 'brand-logo big' }, 'AH'),
      h('div', null,
        h('div', { class: 'auth-title' }, 'AndroidHelp 控制台'),
        h('div', { class: 'auth-sub' }, '在浏览器中远程管理已连接的 Android 设备'),
      ),
    ),
    ...children,
  );
  appEl.appendChild(h('div', { class: 'auth-page' }, card));
  return card;
}

function renderInitView() {
  const codeInput = h('input', { class: 'input', type: 'text', placeholder: '例如 ABCD-EFGH', autocomplete: 'off', spellcheck: 'false' });
  const pwInput = h('input', { class: 'input', type: 'password', placeholder: '至少 8 位', autocomplete: 'new-password' });
  const pw2Input = h('input', { class: 'input', type: 'password', placeholder: '再次输入密码', autocomplete: 'new-password' });
  const errEl = h('div', { class: 'auth-error hidden' });
  const btn = h('button', { class: 'btn btn-primary btn-block', type: 'submit' }, '完成初始化并登录');

  const form = h('form', {
    onsubmit: async (e) => {
      e.preventDefault();
      errEl.classList.add('hidden');
      const code = codeInput.value.trim();
      const pw = pwInput.value;
      if (!code) { showAuthError(errEl, '请输入初始化码'); return; }
      if (pw.length < 8) { showAuthError(errEl, '密码至少需要 8 位'); return; }
      if (pw !== pw2Input.value) { showAuthError(errEl, '两次输入的密码不一致'); return; }
      btn.disabled = true;
      btn.textContent = '正在初始化…';
      try {
        await api.initAdmin(code, pw);
        toast('初始化成功，已自动登录', 'success');
        await boot();
      } catch (err) {
        if (err && err.code === 'E_ALREADY_INITIALIZED') {
          toast('服务端已完成初始化，请直接登录', 'info');
          await boot();
          return;
        }
        showAuthError(errEl, errorText(err));
        btn.disabled = false;
        btn.textContent = '完成初始化并登录';
      }
    },
  },
    h('label', { class: 'field-label' }, '一次性初始化码'),
    codeInput,
    h('label', { class: 'field-label' }, '设置管理员密码'),
    pwInput,
    h('label', { class: 'field-label' }, '确认密码'),
    pw2Input,
    errEl,
    btn,
  );

  authShell([
    h('div', { class: 'auth-desc' },
      '首次使用需要先设置管理员密码。请查看运行服务端的窗口（控制台）中打印的 ',
      h('strong', null, '【首次使用 · 一次性初始化码】'),
      '，输入后设置密码（至少 8 位）。初始化完成后该码立即失效。'),
    form,
  ]);
  setTimeout(() => codeInput.focus(), 30);
}

function showAuthError(el, msg) {
  el.textContent = msg;
  el.classList.remove('hidden');
}

function renderLoginView() {
  const pwInput = h('input', { class: 'input', type: 'password', placeholder: '管理员密码', autocomplete: 'current-password' });
  const errEl = h('div', { class: 'auth-error hidden' });
  const btn = h('button', { class: 'btn btn-primary btn-block', type: 'submit' }, '登录');
  let countdownTimer = null;

  function startCountdown(seconds) {
    if (countdownTimer) clearInterval(countdownTimer);
    let remain = Math.max(1, Math.ceil(seconds));
    const tick = () => {
      if (remain <= 0) {
        clearInterval(countdownTimer);
        countdownTimer = null;
        btn.disabled = false;
        btn.textContent = '登录';
        errEl.classList.add('hidden');
        return;
      }
      btn.disabled = true;
      btn.textContent = `请等待 ${remain} 秒`;
      errEl.textContent = `登录失败次数过多，已暂时锁定，请在 ${remain} 秒后重试`;
      errEl.classList.remove('hidden');
      remain--;
    };
    tick();
    countdownTimer = setInterval(tick, 1000);
  }

  const form = h('form', {
    onsubmit: async (e) => {
      e.preventDefault();
      if (btn.disabled) return;
      errEl.classList.add('hidden');
      const pw = pwInput.value;
      if (!pw) { showAuthError(errEl, '请输入管理员密码'); return; }
      btn.disabled = true;
      btn.textContent = '正在登录…';
      try {
        await api.login(pw);
        await boot();
      } catch (err) {
        if (err && err.code === 'E_RATE_LIMITED' && err.retryAfterSeconds > 0) {
          pwInput.value = '';
          startCountdown(err.retryAfterSeconds);
          return;
        }
        if (err && err.code === 'E_NOT_INITIALIZED') {
          toast('服务端尚未初始化，请刷新页面', 'info');
          await boot();
          return;
        }
        showAuthError(errEl, errorText(err));
        btn.disabled = false;
        btn.textContent = '登录';
      }
    },
  },
    h('label', { class: 'field-label' }, '管理员密码'),
    pwInput,
    errEl,
    btn,
  );

  authShell([
    h('div', { class: 'auth-desc' }, '请输入管理员密码登录控制台。连续失败 5 次会按来源 IP 临时锁定（并逐次递增等待时间）。'),
    form,
  ]);
  setTimeout(() => pwInput.focus(), 30);
}

function teardownConsole() {
  if (S.ws) {
    try { S.ws.close(); } catch (e) { /* ignore */ }
    S.ws = null;
  }
  if (S.current) {
    if (S.current.type === 'device') {
      for (const mod of S.current.modules.values()) {
        try { mod.instance.unmount(); } catch (e) { /* ignore */ }
      }
    } else if (S.current.type === 'page' && typeof S.current.cleanup === 'function') {
      try { S.current.cleanup(); } catch (e) { /* ignore */ }
    }
    S.current = null;
  }
  S.shell = null;
  S.devices.clear();
  S.info = null;
  S.me = null;
}

function handleUnauthorized() {
  if (!S.shell) return;
  toast('登录已失效，请重新登录', 'error');
  teardownConsole();
  renderLoginView();
}

window.addEventListener('ah:unauthorized', handleUnauthorized);

// ---------------------------------------------------------------------------
// 主界面外壳
// ---------------------------------------------------------------------------

async function enterConsole() {
  let me, info, devs;
  try {
    [me, info, devs] = await Promise.all([api.getMe(), api.getInfo(), api.getDevices()]);
  } catch (e) {
    if (e && e.status === 401) return; // 交给全局 unauthorized 处理
    renderFatal('加载控制台数据失败：' + errorText(e));
    return;
  }
  S.me = me;
  S.info = info;
  S.devices.clear();
  for (const d of devs.devices || []) S.devices.set(d.id, d);

  buildShell();

  S.ws = new ConsoleWS();
  wireWs(S.ws);
  S.ws.connect();

  if (!S.booted) {
    S.booted = true;
    window.addEventListener('hashchange', handleRoute);
  }
  handleRoute();
}

function buildShell() {
  clear(appEl);
  const deviceListEl = h('div', { class: 'device-list' });
  const navLogs = h('a', { class: 'nav-item', href: '#/logs' }, '操作日志');
  const navSettings = h('a', { class: 'nav-item', href: '#/settings' }, '设置');
  const logoutBtn = h('button', {
    class: 'btn btn-sm btn-soft',
    onclick: async () => {
      try { await api.logout(); } catch (e) { /* ignore */ }
      teardownConsole();
      renderLoginView();
    },
  }, '退出登录');
  const connBanner = h('div', { class: 'conn-banner hidden' }, '控制台连接已断开，正在自动重连…');
  const mainContent = h('div', { class: 'main-content' });

  const shell = h('div', { class: 'app-shell' },
    h('aside', { class: 'sidebar' },
      h('div', { class: 'brand' },
        h('div', { class: 'brand-logo' }, 'AH'),
        h('div', null,
          h('div', { class: 'brand-name' }, 'AndroidHelp'),
          h('div', { class: 'brand-sub' }, '远程控制台'),
        ),
      ),
      h('div', { class: 'sidebar-title' }, '设备列表'),
      deviceListEl,
      h('nav', { class: 'sidebar-nav' }, navLogs, navSettings),
      h('div', { class: 'sidebar-footer' },
        h('span', { class: 'hint' }, `v${S.info?.version || '-'} · 协议 v${S.info?.protocolVersion ?? 1}`),
        logoutBtn,
      ),
    ),
    h('main', { class: 'main' }, connBanner, mainContent),
  );

  appEl.appendChild(shell);
  S.shell = shell;
  S.deviceListEl = deviceListEl;
  S.connBanner = connBanner;
  S.mainContent = mainContent;
  S.navLogs = navLogs;
  S.navSettings = navSettings;
  renderDeviceList();
}

// ---------------------------------------------------------------------------
// WebSocket 事件接线
// ---------------------------------------------------------------------------

function wireWs(ws) {
  ws.on('devices', (ev) => {
    S.devices.clear();
    for (const d of ev.devices || []) S.devices.set(d.id, d);
    renderDeviceList();
    refreshDeviceHeader();
    if (S.current && S.current.type === 'welcome') renderWelcome();
  });
  ws.on('device', (ev) => {
    if (!ev.device) return;
    S.devices.set(ev.device.id, ev.device);
    renderDeviceList();
    refreshDeviceHeader();
    if (S.current && S.current.type === 'welcome') renderWelcome();
  });
  ws.on('device.offline', (ev) => {
    if (ev.device) S.devices.set(ev.device.id, ev.device);
    else if (ev.deviceId && S.devices.has(ev.deviceId)) {
      const d = S.devices.get(ev.deviceId);
      d.online = false;
      if (ev.lastOnlineAt) d.lastOnlineAt = ev.lastOnlineAt;
    }
    renderDeviceList();
    refreshDeviceHeader();
    if (S.current && S.current.type === 'welcome') renderWelcome();
  });
  ws.on('watch', (ev) => {
    if (!ev || ev.notFound) return;
    if (ev.device) S.devices.set(ev.device.id, ev.device);
    renderDeviceList();
    refreshDeviceHeader();
  });
  ws.on('close', () => {
    S.wsHadDisconnect = true;
    if (S.connBanner) S.connBanner.classList.remove('hidden');
    toast('控制台连接已断开，正在自动重连…', 'error');
  });
  ws.on('open', async () => {
    if (S.connBanner) S.connBanner.classList.add('hidden');
    if (S.wsHadDisconnect) {
      S.wsHadDisconnect = false;
      toast('控制台已重新连接', 'success');
    }
    try {
      const res = await api.getDevices();
      S.devices.clear();
      for (const d of res.devices || []) S.devices.set(d.id, d);
      renderDeviceList();
      refreshDeviceHeader();
      if (S.current && S.current.type === 'device') {
        S.ws.watch(S.current.deviceId);
      }
    } catch (e) { /* 401 等交给全局处理 */ }
  });
}

// ---------------------------------------------------------------------------
// 设备列表
// ---------------------------------------------------------------------------

function sortedDevices() {
  const arr = Array.from(S.devices.values());
  arr.sort((a, b) => {
    if (!!a.online !== !!b.online) return a.online ? -1 : 1;
    return (b.lastOnlineAt || 0) - (a.lastOnlineAt || 0);
  });
  return arr;
}

function renderDeviceList() {
  if (!S.deviceListEl) return;
  clear(S.deviceListEl);
  const list = sortedDevices();
  if (list.length === 0) {
    S.deviceListEl.appendChild(h('div', { class: 'device-empty' },
      '暂无设备。请在手机 App 的「设置」中填写服务器地址与设备 Token 并点击「连接」。'));
    return;
  }
  const curId = S.current && S.current.type === 'device' ? S.current.deviceId : null;
  for (const d of list) {
    const item = h('div', {
      class: 'device-item' + (d.id === curId ? ' selected' : '') + (d.online ? '' : ' offline'),
      title: d.id,
      onclick: () => { location.hash = `#/device/${encodeURIComponent(d.id)}/terminal`; },
    },
      h('div', { class: 'device-item-top' },
        h('span', { class: 'device-name' }, d.name || d.model || 'Android 设备'),
        h('span', { class: 'device-online' }, h('span', { class: 'dot ' + (d.online ? 'dot-on' : 'dot-off') }), d.online ? '在线' : '离线'),
      ),
      h('div', { class: 'device-item-mid' },
        h('span', { class: 'device-model' }, [d.model, d.androidVersion ? 'Android ' + d.androidVersion : ''].filter(Boolean).join(' · ') || '—'),
        privilegeBadge(d.privilegeMode),
      ),
      h('div', { class: 'device-item-bottom' },
        d.online
          ? `权限：${d.privilegeSummary || d.privilegeMode || '-'}`
          : (d.lastOnlineAt ? `最后在线：${formatRelative(d.lastOnlineAt)}` : '尚未连接过'),
      ),
    );
    S.deviceListEl.appendChild(item);
  }
}

// ---------------------------------------------------------------------------
// 路由
// ---------------------------------------------------------------------------

function updateNavActive(hash) {
  if (S.navLogs) S.navLogs.classList.toggle('active', hash.startsWith('#/logs'));
  if (S.navSettings) S.navSettings.classList.toggle('active', hash.startsWith('#/settings'));
}

function handleRoute() {
  if (!S.shell) return;
  const hash = location.hash || '';
  updateNavActive(hash);
  const m = hash.match(/^#\/device\/([^/]+)(?:\/([a-z]+))?/);
  if (m) {
    let id;
    try { id = decodeURIComponent(m[1]); } catch (e) { id = m[1]; }
    let tab = m[2] || 'terminal';
    if (!DEVICE_TABS.some((t) => t.id === tab)) tab = 'terminal';
    openDevicePage(id, tab);
    return;
  }
  if (hash.startsWith('#/logs')) { showLogsPage(); return; }
  if (hash.startsWith('#/settings')) { showSettingsPage(); return; }
  showWelcomePage();
}

function closeCurrent() {
  const cur = S.current;
  if (!cur) return;
  if (cur.type === 'device') {
    for (const mod of cur.modules.values()) {
      try { mod.instance.unmount(); } catch (e) { console.warn(e); }
    }
    if (S.ws && S.ws.isOpen()) { try { S.ws.unwatch(); } catch (e) { /* ignore */ } }
  } else if (cur.type === 'page' && typeof cur.cleanup === 'function') {
    try { cur.cleanup(); } catch (e) { /* ignore */ }
  }
  S.current = null;
}

function showWelcomePage() {
  closeCurrent();
  S.current = { type: 'welcome' };
  renderWelcome();
  renderDeviceList();
}

function showSettingsPage() {
  closeCurrent();
  S.current = { type: 'page', cleanup: null };
  clear(S.mainContent);
  const page = h('div', { class: 'page' },
    h('div', { class: 'page-head' },
      h('div', { class: 'page-title' }, '设置'),
      h('div', { class: 'page-sub' }, '管理员密码、设备接入 Token、会话时长与接入说明。'),
    ),
  );
  const body = h('div');
  page.appendChild(body);
  S.mainContent.appendChild(page);
  createSettingsView(body);
}

function showLogsPage() {
  closeCurrent();
  clear(S.mainContent);
  const container = h('div');
  S.mainContent.appendChild(container);
  const cleanup = createLogsView(container, {
    ws: S.ws,
    getDevices: () => sortedDevices(),
  });
  S.current = { type: 'page', cleanup };
}

function renderWelcome() {
  if (!S.mainContent) return;
  clear(S.mainContent);
  const list = sortedDevices();
  const online = list.filter((d) => d.online).length;
  const info = S.info || {};
  const wsUrls = Array.isArray(info.deviceWsUrls) ? info.deviceWsUrls : [];
  const page = h('div', { class: 'page welcome-page' },
    h('div', { class: 'welcome-hero card' },
      h('h1', null, '欢迎使用 AndroidHelp 控制台'),
      h('p', { class: 'muted' }, `当前有 ${online} 台设备在线，共 ${list.length} 台已登记设备。`),
      h('p', null, 'Android 客户端主动出站连接本服务端；在左侧选择一台设备即可使用终端、实时投屏与操控、文件传输、应用管理、设备状态与远程按键。'),
    ),
  );
  if (list.length > 0) {
    page.appendChild(h('div', { class: 'section-title' }, '设备总览'));
    const grid = h('div', { class: 'welcome-devices' });
    for (const d of list) {
      grid.appendChild(h('div', {
        class: 'welcome-device card',
        onclick: () => { location.hash = `#/device/${encodeURIComponent(d.id)}/terminal`; },
      },
        h('div', { class: 'welcome-device-top' },
          h('strong', null, d.name || d.model),
          h('span', { class: 'device-online' }, h('span', { class: 'dot ' + (d.online ? 'dot-on' : 'dot-off') }), d.online ? '在线' : '离线'),
        ),
        h('div', { class: 'muted' }, `${d.model || '-'} · Android ${d.androidVersion || '-'} · ${d.online ? '权限 ' + (d.privilegeMode || '-') : '最后在线 ' + formatRelative(d.lastOnlineAt)}`),
      ));
    }
    page.appendChild(grid);
  } else {
    page.appendChild(h('div', { class: 'card welcome-steps' },
      h('div', { class: 'card-title' }, '还没有设备连接，按下面步骤接入手机：'),
      h('ol', { class: 'steps' },
        h('li', null, '在手机上安装并打开 AndroidHelp 客户端（被控端）；'),
        h('li', null, '在「权限」页完成 Root 授权，或启动 Shizuku 并点「请求授权」；'),
        h('li', null, '在「设置」页填写服务器地址：',
          wsUrls.length ? wsUrls.map((u) => h('code', { class: 'inline-code' }, u)) : h('code', { class: 'inline-code' }, 'ws://127.0.0.1:8080/'),
          '（地址为根路径 /；明文 ws 需在手机 App 设置中打开「允许明文 ws」开关；公网请用 frp HTTPS 转发并填 wss://你的域名/）'),
        h('li', null, '在同一页填入设备接入 Token（点左下角「设置」查看 / 复制）；'),
        h('li', null, '回到手机首页点「连接」，连接成功后本页左侧会出现这台设备（在线）。'),
      ),
      h('div', { class: 'hint' }, `控制台访问地址：${(info.consoleUrls || []).join('  |  ') || '-'}`),
    ));
  }
  S.mainContent.appendChild(page);
}

// ---------------------------------------------------------------------------
// 设备详情页
// ---------------------------------------------------------------------------

async function openDevicePage(id, tabId) {
  const cur = S.current;
  if (cur && cur.type === 'device' && cur.deviceId === id) {
    if (cur.tabId !== tabId) switchTab(tabId);
    return;
  }
  closeCurrent();
  if (!S.devices.has(id)) {
    try {
      const res = await api.getDevice(id);
      if (res && res.device) S.devices.set(id, res.device);
    } catch (e) {
      if (S.current) return; // 期间已切换路由
      clear(S.mainContent);
      S.current = { type: 'page', cleanup: null };
      S.mainContent.appendChild(h('div', { class: 'page' },
        h('div', { class: 'empty-state' },
          h('div', { class: 'error-text' }, '设备不存在或读取失败：' + errorText(e)),
          h('div', { style: { marginTop: '10px' } },
            h('button', { class: 'btn btn-sm', onclick: () => { location.hash = '#/devices'; } }, '返回总览')),
        ),
      ));
      return;
    }
  }
  if (S.current && S.current.type === 'device') {
    // 并发路由切换保护
    if (S.current.deviceId !== id) return;
  }
  const headerEl = h('div', { class: 'device-header' });
  const tabsEl = h('div', { class: 'device-tabs' });
  const contentWrap = h('div', { class: 'device-tab-content' });
  const page = h('div', { class: 'device-page' }, headerEl, tabsEl, contentWrap);
  clear(S.mainContent);
  S.mainContent.appendChild(page);

  const current = { type: 'device', deviceId: id, tabId: null, modules: new Map(), headerEl, tabsEl, contentWrap };
  S.current = current;

  for (const t of DEVICE_TABS) {
    const btn = h('button', {
      class: 'device-tab', dataset: { tab: t.id },
      onclick: () => {
        const target = `#/device/${encodeURIComponent(id)}/${t.id}`;
        if (location.hash === target) switchTab(t.id);
        else location.hash = target;
      },
    }, t.label);
    tabsEl.appendChild(btn);
  }

  renderDeviceHeader();
  renderDeviceList();
  if (S.ws && S.ws.isOpen()) S.ws.watch(id);
  switchTab(tabId);
}

function switchTab(tabId) {
  const cur = S.current;
  if (!cur || cur.type !== 'device') return;
  const prevTab = cur.tabId;
  if (prevTab && cur.modules.has(prevTab)) {
    try { cur.modules.get(prevTab).instance.onHide(); } catch (e) { console.warn(e); }
  }
  for (const [tid, mod] of cur.modules) {
    mod.pane.style.display = tid === tabId ? 'block' : 'none';
  }
  let mod = cur.modules.get(tabId);
  if (!mod) {
    const def = DEVICE_TABS.find((t) => t.id === tabId) || DEVICE_TABS[0];
    const pane = h('div', { class: 'tab-pane' });
    cur.contentWrap.appendChild(pane);
    const instance = def.create({
      ws: S.ws,
      deviceId: cur.deviceId,
      getDevice: () => S.devices.get(cur.deviceId) || null,
    });
    mod = { def, pane, instance };
    cur.modules.set(def.id, mod);
    try { instance.mount(pane); } catch (e) {
      console.error('[tab] mount failed', def.id, e);
      pane.appendChild(h('div', { class: 'empty-state error-text' }, '标签页初始化失败：' + errorText(e)));
    }
  }
  cur.tabId = tabId;
  mod.pane.style.display = 'block';
  for (const btn of cur.tabsEl.querySelectorAll('.device-tab')) {
    btn.classList.toggle('active', btn.dataset.tab === tabId);
  }
  try { mod.instance.onShow(); } catch (e) { console.warn(e); }
}

function refreshDeviceHeader() {
  renderDeviceHeader();
}

function renderDeviceHeader() {
  const cur = S.current;
  if (!cur || cur.type !== 'device' || !cur.headerEl) return;
  const d = S.devices.get(cur.deviceId);
  clear(cur.headerEl);
  if (!d) {
    cur.headerEl.appendChild(h('div', { class: 'device-title-row' }, h('h1', { class: 'device-title' }, cur.deviceId)));
    return;
  }
  const subParts = [
    d.model,
    d.manufacturer,
    d.androidVersion ? `Android ${d.androidVersion}${d.sdkInt ? '（API ' + d.sdkInt + '）' : ''}` : '',
    d.appVersion ? `客户端 ${d.appVersion}` : '',
    d.remoteAddr ? `来源 ${d.remoteAddr}` : '',
    d.online ? `连接于 ${formatTime(d.connectedAt)}` : (d.lastOnlineAt ? `最后在线 ${formatTime(d.lastOnlineAt)}` : ''),
  ].filter(Boolean);
  cur.headerEl.appendChild(h('div', { class: 'device-title-row' },
    h('h1', { class: 'device-title' }, d.name || d.model || 'Android 设备'),
    d.online ? h('span', { class: 'badge badge-green' }, '在线') : h('span', { class: 'badge badge-gray' }, '离线'),
    privilegeBadge(d.privilegeMode),
    h('span', { class: 'hint' }, d.privilegeSummary || ''),
  ));
  cur.headerEl.appendChild(h('div', { class: 'device-sub' }, subParts.join(' · ')));
}

// ---------------------------------------------------------------------------
// 启动
// ---------------------------------------------------------------------------

boot();