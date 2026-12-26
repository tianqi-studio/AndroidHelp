// apps.js —— 应用标签页：应用列表 / 搜索、启动、强停、卸载、停用启用、上传 APK 流式安装

import { h, clear, toast, errorText, modal, debounce, formatBytes } from './ui.js';
import { installUrl } from './api.js';

export function createAppsTab(ctx) {
  const ws = ctx.ws;
  const deviceId = ctx.deviceId;

  let root = null;
  let searchInput = null, sysCheck = null, refreshBtn = null, installBtn = null, fileInput = null, countEl = null;
  let installPanelEl = null, listWrapEl = null;

  let apps = [];
  let loading = false;
  let loadedAt = 0;
  let searchText = '';
  let includeSystem = true;
  const busy = new Set();
  let installJob = null;

  function mount(container) {
    root = container;
    clear(root);

    searchInput = h('input', {
      class: 'input input-sm', type: 'search', placeholder: '搜索应用（名称 / 包名）',
      oninput: debounce(() => { searchText = searchInput.value.trim().toLowerCase(); renderList(); }, 120),
    });
    sysCheck = h('input', { type: 'checkbox', checked: true, onchange: () => { includeSystem = sysCheck.checked; renderList(); } });
    refreshBtn = h('button', { class: 'btn btn-sm', onclick: () => loadApps(true) }, '刷新');
    fileInput = h('input', { type: 'file', accept: '.apk,application/vnd.android.package-archive', class: 'hidden', onchange: () => onApkPicked() });
    installBtn = h('button', { class: 'btn btn-sm btn-primary', onclick: () => fileInput.click() }, '安装 APK…');
    countEl = h('span', { class: 'hint' });

    root.appendChild(h('div', { class: 'apps-toolbar' },
      searchInput,
      h('label', { class: 'checkbox-label' }, sysCheck, ' 包含系统应用'),
      h('span', { class: 'flex-spacer' }),
      countEl, refreshBtn, installBtn, fileInput,
    ));
    installPanelEl = h('div', { class: 'install-panel hidden' });
    listWrapEl = h('div', { class: 'apps-list-wrap' });
    root.appendChild(installPanelEl);
    root.appendChild(listWrapEl);
    renderAll();
  }

  async function loadApps(force = false) {
    if (loading) return;
    if (!force && apps.length > 0 && Date.now() - loadedAt < 30000) return;
    if (!ws.isOpen()) { renderList(); return; }
    loading = true;
    renderList();
    try {
      const res = await ws.req(deviceId, 'app.list', { includeSystem: true }, { timeoutMs: 45000 });
      apps = Array.isArray(res.apps) ? res.apps : [];
      loadedAt = Date.now();
    } catch (e) {
      toast('读取应用列表失败：' + errorText(e), 'error');
    } finally {
      loading = false;
      renderList();
    }
  }

  function renderAll() {
    renderList();
    renderInstallPanel();
  }

  function renderList() {
    if (!listWrapEl) return;
    clear(listWrapEl);
    if (loading && apps.length === 0) {
      listWrapEl.appendChild(h('div', { class: 'empty-state' }, '正在读取应用列表…（设备应用较多时可能需要几秒）'));
      return;
    }
    const filtered = apps.filter((a) => {
      if (!includeSystem && a.isSystem) return false;
      if (!searchText) return true;
      return String(a.label || '').toLowerCase().includes(searchText) || String(a.packageName || '').toLowerCase().includes(searchText);
    });
    if (countEl) countEl.textContent = `共 ${filtered.length} / ${apps.length} 个应用`;
    if (filtered.length === 0) {
      listWrapEl.appendChild(h('div', { class: 'empty-state' }, apps.length === 0 ? '暂无应用数据，点击「刷新」重试' : '没有匹配的应用'));
      return;
    }
    const thead = h('thead', null, h('tr', null,
      h('th', null, '应用'), h('th', null, '包名'), h('th', null, '版本'), h('th', null, '系统'), h('th', null, '状态'), h('th', { class: 'col-actions' }, '操作'),
    ));
    const tbody = h('tbody');
    for (const app of filtered) {
      const isBusy = busy.has(app.packageName);
      const rowBusy = isBusy || !ws.isOpen();
      const btn = (label, cls, fn, title) => h('button', { class: `btn btn-xs ${cls || ''}`, disabled: rowBusy, title: title || '', onclick: fn }, label);
      const versionText = app.versionName ? `${app.versionName}${app.versionCode ? ' (' + app.versionCode + ')' : ''}` : String(app.versionCode || '-');
      tbody.appendChild(h('tr', null,
        h('td', { class: 'col-app-label' }, h('span', { class: 'app-label' }, app.label || app.packageName || '(未知应用)')),
        h('td', { class: 'mono col-pkg', title: app.packageName }, app.packageName || '-'),
        h('td', { class: 'mono' }, versionText),
        h('td', null, app.isSystem ? h('span', { class: 'badge badge-gray' }, '系统') : h('span', { class: 'badge badge-blue' }, '第三方')),
        h('td', null, app.enabled
          ? h('span', { class: 'badge badge-green' }, '已启用')
          : h('span', { class: 'badge badge-orange' }, '已停用')),
        h('td', { class: 'col-actions' },
          btn('启动', '', () => launchApp(app), 'monkey 启动 LAUNCHER Activity'),
          btn('强行停止', '', () => forceStopApp(app), 'am force-stop'),
          btn(app.enabled ? '停用' : '启用', '', () => toggleEnabled(app), app.enabled ? 'pm disable-user' : 'pm enable'),
          btn('卸载', 'btn-danger-ghost', () => uninstallApp(app), 'pm uninstall'),
        ),
      ));
    }
    listWrapEl.appendChild(h('table', { class: 'table apps-table' }, thead, tbody));
  }

  async function callAppOp(type, payload, { timeoutMs = 30000 } = {}) {
    busy.add(payload.packageName);
    renderList();
    try {
      const res = await ws.req(deviceId, type, payload, { timeoutMs });
      return res || {};
    } finally {
      busy.delete(payload.packageName);
      renderList();
    }
  }

  async function launchApp(app) {
    try {
      const res = await callAppOp('app.launch', { packageName: app.packageName }, { timeoutMs: 30000 });
      if (res.success) toast(`已启动：${app.label || app.packageName}`, 'success');
      else toast(`启动失败：${res.message || res.output || '未知错误'}`, 'error', 5000);
    } catch (e) {
      toast('启动失败：' + errorText(e), 'error');
    }
  }

  async function forceStopApp(app) {
    const ok = await modal({
      title: '强行停止应用', danger: true, confirmText: '强行停止',
      body: h('div', { class: 'modal-message' }, `确定强行停止「${app.label || app.packageName}」吗？\n未保存的进度可能丢失。`),
    });
    if (ok !== true) return;
    try {
      const res = await callAppOp('app.forceStop', { packageName: app.packageName }, { timeoutMs: 20000 });
      if (res.success) toast(`已强行停止：${app.label || app.packageName}`, 'success');
      else toast(`强行停止失败：${res.message || res.output || '未知错误'}`, 'error', 5000);
    } catch (e) {
      toast('强行停止失败：' + errorText(e), 'error');
    }
  }

  async function uninstallApp(app) {
    const ok = await modal({
      title: '卸载应用', danger: true, confirmText: '卸载',
      body: h('div', { class: 'modal-message' }, `确定卸载「${app.label || app.packageName}」吗？\n包名：${app.packageName}\n（keepData=false，应用数据会一并移除）`),
    });
    if (ok !== true) return;
    try {
      const res = await callAppOp('app.uninstall', { packageName: app.packageName, keepData: false }, { timeoutMs: 30000 });
      if (res.success) { toast(`已卸载：${app.label || app.packageName}`, 'success'); loadApps(true); }
      else toast(`卸载失败：${res.message || res.output || '未知错误'}`, 'error', 5000);
    } catch (e) {
      toast('卸载失败：' + errorText(e), 'error');
    }
  }

  async function toggleEnabled(app) {
    const enabling = !app.enabled;
    if (!enabling) {
      const ok = await modal({
        title: '停用应用', danger: true, confirmText: '停用',
        body: h('div', { class: 'modal-message' }, `确定停用「${app.label || app.packageName}」吗？\n停用后应用将从桌面消失，部分系统关键应用被停用可能导致设备异常。`),
      });
      if (ok !== true) return;
    }
    try {
      const res = await callAppOp('app.setEnabled', { packageName: app.packageName, enabled: enabling }, { timeoutMs: 20000 });
      if (res.success) { toast(`${enabling ? '已启用' : '已停用'}：${app.label || app.packageName}`, 'success'); loadApps(true); }
      else toast(`${enabling ? '启用' : '停用'}失败：${res.message || res.output || '未知错误'}`, 'error', 5000);
    } catch (e) {
      toast(`${enabling ? '启用' : '停用'}失败：` + errorText(e), 'error');
    }
  }

  // ------------------------------------------------------------------
  // APK 安装
  // ------------------------------------------------------------------

  function onApkPicked() {
    const file = fileInput.files && fileInput.files[0];
    fileInput.value = '';
    if (!file) return;
    if (!ws.isOpen()) { toast('控制台连接已断开，请等待重连后再试', 'error'); return; }
    if (installJob && installJob.status === 'running') { toast('已有 APK 安装任务进行中，请等待完成或先取消', 'info'); return; }
    if (file.size <= 0) { toast('APK 文件为空', 'error'); return; }
    if (!/\.apk$/i.test(file.name)) {
      // 不强制阻止，但提示一下
      toast('提示：所选文件不是 .apk 扩展名，仍尝试按 APK 安装', 'info');
    }
    const job = {
      fileName: file.name, loaded: 0, total: file.size, status: 'running',
      success: false, message: '', xhr: null,
    };
    installJob = job;
    renderInstallPanel();
    renderList();

    const xhr = new XMLHttpRequest();
    job.xhr = xhr;
    xhr.open('POST', installUrl(deviceId, file.name));
    xhr.setRequestHeader('X-Requested-With', 'AndroidHelpConsole');
    xhr.timeout = 0;
    xhr.upload.onprogress = (e) => {
      if (e.lengthComputable) {
        job.loaded = e.loaded;
        if (e.total) job.total = e.total;
        renderInstallPanel();
      }
    };
    xhr.onload = () => {
      job.xhr = null;
      let data = null;
      try { data = JSON.parse(xhr.responseText); } catch (e) { data = null; }
      if (xhr.status === 200 && data && data.ok) {
        job.loaded = job.total;
        job.success = !!data.success;
        job.status = data.success ? 'done' : 'failed';
        job.message = data.message || (data.success ? 'Success' : 'pm install 返回失败（无输出）');
        if (data.success) toast(`安装成功：${file.name}`, 'success');
        else toast(`安装失败：${job.message}`, 'error', 6000);
      } else {
        job.status = 'failed';
        job.success = false;
        job.message = (data && data.error && data.error.message) || `安装请求失败（HTTP ${xhr.status}）`;
        toast(`安装失败：${job.message}`, 'error', 6000);
      }
      renderInstallPanel();
      renderList();
      loadApps(true);
    };
    xhr.onerror = () => {
      if (job.status !== 'cancelled') {
        job.status = 'failed';
        job.message = '网络错误或服务端不可达';
        toast('安装失败：' + job.message, 'error');
      }
      job.xhr = null;
      renderInstallPanel();
      renderList();
    };
    xhr.onabort = () => {
      job.status = 'cancelled';
      job.message = '已取消（服务端会通知设备中止安装并清理临时文件）';
      job.xhr = null;
      renderInstallPanel();
      renderList();
    };
    try {
      xhr.send(file);
    } catch (e) {
      job.status = 'failed';
      job.message = '发送失败：' + errorText(e);
      renderInstallPanel();
      renderList();
    }
  }

  function renderInstallPanel() {
    if (!installPanelEl) return;
    clear(installPanelEl);
    const job = installJob;
    if (installBtn) installBtn.disabled = !!(job && job.status === 'running');
    if (!job) { installPanelEl.classList.add('hidden'); return; }
    installPanelEl.classList.remove('hidden');
    const percent = job.total > 0 ? Math.min(100, Math.floor((job.loaded / job.total) * 100)) : (job.status === 'running' ? 0 : 100);
    let statusText = '';
    if (job.status === 'running') {
      statusText = job.loaded >= job.total && job.total > 0
        ? 'APK 已上传完成，正在设备上执行 pm install（最长约 180 秒），请稍候…'
        : `正在上传 APK：${formatBytes(job.loaded)} / ${formatBytes(job.total)}（${percent}%）`;
    } else if (job.status === 'done') {
      statusText = '安装成功：' + (job.message || 'Success');
    } else if (job.status === 'cancelled') {
      statusText = job.message || '已取消';
    } else {
      statusText = '安装失败：' + (job.message || '未知错误');
    }
    const cls = job.status === 'done' ? 'install-ok' : job.status === 'failed' ? 'install-fail' : job.status === 'cancelled' ? 'install-cancel' : '';
    installPanelEl.appendChild(h('div', { class: `install-box ${cls}` },
      h('div', { class: 'install-head' },
        h('strong', null, 'APK 安装：' + job.fileName),
        h('span', { class: 'flex-spacer' }),
        job.status === 'running'
          ? h('button', { class: 'btn btn-xs btn-danger-ghost', onclick: () => { try { job.xhr && job.xhr.abort(); } catch (e) { /* ignore */ } } }, '取消安装')
          : h('button', { class: 'btn btn-xs', onclick: () => { installJob = null; renderInstallPanel(); } }, '关闭'),
      ),
      h('div', { class: 'progress' }, h('div', {
        class: `progress-inner ${job.status === 'failed' ? 'progress-fail' : job.status === 'done' ? 'progress-ok' : ''}`,
        style: { width: `${percent}%` },
      })),
      h('div', { class: 'install-status' }, statusText),
    ));
  }

  function onShow() {
    if (!ws.isOpen()) return;
    if (apps.length === 0 || Date.now() - loadedAt > 60000) loadApps();
    else renderList();
  }

  function onHide() { /* 安装任务继续 */ }

  function unmount() {
    if (installJob && installJob.status === 'running' && installJob.xhr) {
      try { installJob.xhr.abort(); } catch (e) { /* ignore */ }
    }
    clear(root);
    root = null;
  }

  return { mount, onShow, onHide, unmount };
}