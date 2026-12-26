// files.js —— 文件标签页：目录浏览、下载、上传（进度/取消）、新建文件夹、重命名、删除、传输任务列表

import { h, clear, toast, errorText, modal, promptModal, formatBytes, formatTime, dirname, joinPath } from './ui.js';
import { downloadUrl, uploadUrl } from './api.js';

const MAX_LOCAL_UPLOADS = 30;

export function createFilesTab(ctx) {
  const ws = ctx.ws;
  const deviceId = ctx.deviceId;

  let root = null;
  let crumbsEl = null, tableWrapEl = null, errorEl = null, transferListEl = null, fileInput = null, uploadHintEl = null, refreshBtn = null, upBtn = null;
  let cwd = '/sdcard';
  let entries = [];
  let loading = false;
  let loadedOnce = false;
  let lastLoadedAt = 0;
  let errorMsg = '';

  const serverTransfers = new Map();
  const localUploads = [];
  let uploadSeq = 0;
  const offs = [];

  function mount(container) {
    root = container;
    clear(root);

    upBtn = h('button', { class: 'btn btn-sm', title: '返回上级目录', onclick: () => goUp() }, '↑ 上级');
    crumbsEl = h('div', { class: 'crumbs' });
    refreshBtn = h('button', { class: 'btn btn-sm', onclick: () => loadList(cwd) }, '刷新');
    const mkdirBtn = h('button', { class: 'btn btn-sm', onclick: () => makeDir() }, '新建文件夹');
    fileInput = h('input', { type: 'file', multiple: true, class: 'hidden', onchange: () => onFilesPicked() });
    const uploadBtn = h('button', { class: 'btn btn-sm btn-primary', onclick: () => fileInput.click() }, '上传文件到当前目录');
    uploadHintEl = h('span', { class: 'hint' });

    errorEl = h('div', { class: 'error-banner hidden' });
    tableWrapEl = h('div', { class: 'files-table-wrap' });
    transferListEl = h('div', { class: 'transfer-list' });

    root.appendChild(h('div', { class: 'files-toolbar' }, upBtn, crumbsEl, h('span', { class: 'flex-spacer' }), refreshBtn, mkdirBtn));
    root.appendChild(h('div', { class: 'files-toolbar second' }, uploadBtn, fileInput, uploadHintEl));
    root.appendChild(errorEl);
    root.appendChild(tableWrapEl);
    root.appendChild(h('div', { class: 'files-transfers' },
      h('div', { class: 'section-title' }, '传输任务'),
      transferListEl,
    ));

    offs.push(ws.on('transfer', (ev) => {
      if (!ev || ev.deviceId !== deviceId || !ev.transfer) return;
      serverTransfers.set(ev.transfer.id, ev.transfer);
      renderTransfers();
    }));
    offs.push(ws.on('watch', (ev) => {
      if (!ev || ev.deviceId !== deviceId) return;
      if (Array.isArray(ev.transfers)) {
        serverTransfers.clear();
        for (const tv of ev.transfers) serverTransfers.set(tv.id, tv);
      }
      renderTransfers();
    }));
    offs.push(ws.on('open', () => {
      for (const job of localUploads) {
        if (job.status === 'running') {
          job.status = 'failed';
          job.error = '控制台连接已断开，上传中断';
          try { job.xhr && job.xhr.abort(); } catch (e) { /* ignore */ }
        }
      }
      renderTransfers();
    }));
    offs.push(ws.on('close', () => {
      for (const job of localUploads) {
        if (job.status === 'running') {
          job.status = 'failed';
          job.error = '控制台连接已断开，上传中断';
        }
      }
      renderTransfers();
    }));

    render();
  }

  function normalizeEntries(list) {
    const arr = Array.isArray(list) ? list.slice() : [];
    arr.sort((a, b) => {
      const ad = a.type === 'dir' ? 0 : 1;
      const bd = b.type === 'dir' ? 0 : 1;
      if (ad !== bd) return ad - bd;
      return String(a.name || '').toLowerCase().localeCompare(String(b.name || '').toLowerCase());
    });
    return arr;
  }

  async function loadList(path) {
    if (loading) return;
    loading = true;
    errorMsg = '';
    render();
    try {
      const res = await ws.req(deviceId, 'file.list', { path: path || '/' }, { timeoutMs: 30000 });
      cwd = res.path || path || '/';
      entries = normalizeEntries(res.entries);
      loadedOnce = true;
      lastLoadedAt = Date.now();
      errorMsg = '';
    } catch (e) {
      errorMsg = errorText(e);
      if (!loadedOnce) entries = [];
    } finally {
      loading = false;
      render();
    }
  }

  function goUp() {
    if (cwd === '/') return;
    loadList(dirname(cwd));
  }

  function render() {
    if (!root) return;
    renderCrumbs();
    renderTable();
    renderTransfers();
    if (errorEl) {
      if (errorMsg) {
        errorEl.textContent = '操作失败：' + errorMsg;
        errorEl.classList.remove('hidden');
      } else {
        errorEl.classList.add('hidden');
      }
    }
    if (uploadHintEl) uploadHintEl.textContent = `上传目标目录：${cwd}（大文件流式转发，支持进度显示与取消）`;
    if (upBtn) upBtn.disabled = cwd === '/';
    if (refreshBtn) refreshBtn.disabled = loading;
  }

  function renderCrumbs() {
    if (!crumbsEl) return;
    clear(crumbsEl);
    const parts = cwd.split('/').filter(Boolean);
    crumbsEl.appendChild(h('button', { class: 'crumb', title: '/', onclick: () => loadList('/') }, '根目录'));
    let acc = '';
    for (const part of parts) {
      acc += '/' + part;
      const target = acc;
      crumbsEl.appendChild(h('span', { class: 'crumb-sep' }, '/'));
      crumbsEl.appendChild(h('button', { class: 'crumb', title: target, onclick: () => loadList(target) }, part));
    }
  }

  function renderTable() {
    if (!tableWrapEl) return;
    clear(tableWrapEl);
    if (loading && entries.length === 0) {
      tableWrapEl.appendChild(h('div', { class: 'empty-state' }, '正在读取目录…'));
      return;
    }
    if (errorMsg && entries.length === 0) {
      tableWrapEl.appendChild(h('div', { class: 'empty-state' },
        h('div', { class: 'error-text' }, '无法读取目录：' + errorMsg),
        h('div', { style: { marginTop: '10px' } }, h('button', { class: 'btn btn-sm', onclick: () => loadList(cwd) }, '重试')),
      ));
      return;
    }
    if (entries.length === 0) {
      tableWrapEl.appendChild(h('div', { class: 'empty-state' }, '空目录'));
      return;
    }
    const thead = h('thead', null, h('tr', null,
      h('th', null, '名称'), h('th', { class: 'col-size' }, '大小'), h('th', { class: 'col-time' }, '修改时间'), h('th', { class: 'col-mode' }, '权限'), h('th', { class: 'col-actions' }, '操作'),
    ));
    const tbody = h('tbody');
    for (const entry of entries) {
      const icon = entry.type === 'dir' ? '📁' : entry.type === 'link' ? '🔗' : entry.type === 'file' ? '📄' : '📦';
      const nameCell = entry.type === 'dir'
        ? h('button', { class: 'link-btn', title: entry.path, onclick: () => loadList(entry.path) }, icon + ' ' + entry.name)
        : h('span', { class: 'file-name', title: entry.path }, icon + ' ' + entry.name);
      const actions = h('td', { class: 'col-actions' });
      if (entry.type === 'dir') {
        actions.appendChild(h('button', { class: 'btn btn-xs', onclick: () => loadList(entry.path) }, '打开'));
      } else {
        actions.appendChild(h('button', { class: 'btn btn-xs', title: '由浏览器直接下载（服务端流式转发）', onclick: () => downloadEntry(entry) }, '下载'));
      }
      actions.appendChild(h('button', { class: 'btn btn-xs', onclick: () => renameEntry(entry) }, '重命名'));
      actions.appendChild(h('button', { class: 'btn btn-xs btn-danger-ghost', onclick: () => deleteEntry(entry) }, '删除'));
      tbody.appendChild(h('tr', null,
        h('td', { class: 'col-name' }, nameCell),
        h('td', { class: 'col-size' }, entry.type === 'dir' ? '—' : formatBytes(entry.size)),
        h('td', { class: 'col-time' }, formatTime(entry.mtimeMs)),
        h('td', { class: 'col-mode mono' }, entry.mode || '—'),
        actions,
      ));
    }
    tableWrapEl.appendChild(h('table', { class: 'table files-table' }, thead, tbody));
  }

  function statusLabel(s) {
    return ({ running: '进行中', completed: '已完成', failed: '失败', cancelled: '已取消' })[s] || s;
  }

  function dirLabel(d) {
    return ({ download: '下载', upload: '上传', install: '安装' })[d] || d;
  }

  function makeProgressBar(percent) {
    const inner = h('div', { class: 'progress-inner', style: { width: `${Math.max(0, Math.min(100, percent))}%` } });
    return h('div', { class: 'progress' }, inner);
  }

  function makeTransferRow({ direction, path, total, transferred, status, error, onCancel, onDismiss, cancelTitle }) {
    const percent = total > 0 ? Math.min(100, Math.floor((transferred / total) * 100)) : (status === 'completed' ? 100 : 0);
    const right = h('div', { class: 'transfer-actions' });
    if (onCancel) right.appendChild(h('button', { class: 'btn btn-xs btn-danger-ghost', title: cancelTitle || '取消', onclick: onCancel }, '取消'));
    if (onDismiss) right.appendChild(h('button', { class: 'btn btn-xs', onclick: onDismiss }, '移除'));
    return h('div', { class: 'transfer-row' },
      h('div', { class: 'transfer-head' },
        h('span', { class: `badge badge-${direction === 'download' ? 'blue' : direction === 'upload' ? 'green' : 'purple'}` }, dirLabel(direction)),
        h('span', { class: 'transfer-path', title: path }, path),
        h('span', { class: `transfer-status status-${status}` }, statusLabel(status)),
        right,
      ),
      makeProgressBar(percent),
      h('div', { class: 'transfer-meta' },
        `${formatBytes(transferred)} / ${formatBytes(total)}（${percent}%）`,
        error ? h('span', { class: 'error-text' }, ' · ' + error) : null,
      ),
    );
  }

  function renderTransfers() {
    if (!transferListEl) return;
    clear(transferListEl);
    let count = 0;
    // 本页上传任务（带浏览器端进度与取消）
    for (const job of localUploads) {
      count++;
      const waiting = job.status === 'running' && job.total > 0 && job.loaded >= job.total;
      transferListEl.appendChild(makeTransferRow({
        direction: 'upload', path: job.path, total: job.total,
        transferred: job.loaded, status: job.status,
        error: waiting ? '数据已发完，等待设备校验并落盘…' : job.error,
        onCancel: job.status === 'running' ? () => { try { job.xhr && job.xhr.abort(); } catch (e) { /* ignore */ } } : null,
        onDismiss: job.status !== 'running' ? () => { const i = localUploads.indexOf(job); if (i >= 0) localUploads.splice(i, 1); renderTransfers(); } : null,
        cancelTitle: '取消上传（服务端会通知设备取消并删除临时文件）',
      }));
    }
    // 服务端任务（来自设备/服务端状态）
    const list = Array.from(serverTransfers.values()).sort((a, b) => (b.updatedAt || 0) - (a.updatedAt || 0)).slice(0, 30);
    for (const tv of list) {
      count++;
      transferListEl.appendChild(makeTransferRow({
        direction: tv.direction, path: tv.path, total: tv.total, transferred: tv.transferred,
        status: tv.status, error: tv.error,
      }));
    }
    if (count === 0) {
      transferListEl.appendChild(h('div', { class: 'hint' }, '暂无传输任务'));
    }
  }

  async function makeDir() {
    const name = await promptModal({
      title: '新建文件夹',
      label: '文件夹名称（创建在 ' + cwd + '）',
      placeholder: '例如 backup',
      validate: (v) => (v.includes('/') ? '名称不能包含 /' : ''),
    });
    if (!name) return;
    try {
      await ws.req(deviceId, 'file.mkdir', { path: joinPath(cwd, name), parents: true }, { timeoutMs: 25000 });
      toast('已创建文件夹：' + name, 'success');
      await loadList(cwd);
    } catch (e) {
      toast('新建文件夹失败：' + errorText(e), 'error');
    }
  }

  async function renameEntry(entry) {
    const newName = await promptModal({
      title: '重命名',
      label: '新名称',
      value: entry.name,
      validate: (v) => {
        if (v.includes('/')) return '名称不能包含 /';
        if (v === entry.name) return '名称没有变化';
        return '';
      },
    });
    if (!newName || newName === entry.name) return;
    const dst = joinPath(dirname(entry.path), newName);
    try {
      await ws.req(deviceId, 'file.rename', { src: entry.path, dst }, { timeoutMs: 25000 });
      toast(`已重命名为：${newName}`, 'success');
      await loadList(cwd);
    } catch (e) {
      toast('重命名失败：' + errorText(e), 'error');
    }
  }

  async function deleteEntry(entry) {
    let recBox = null;
    let extra = null;
    if (entry.type === 'dir') {
      recBox = h('input', { type: 'checkbox' });
      extra = h('label', { class: 'checkbox-label' }, recBox, ' 递归删除目录及其内容（不勾选时仅能删除空目录）');
    }
    const body = h('div', null,
      h('div', { class: 'modal-message' }, '确定要删除以下内容吗？此操作不可撤销。'),
      h('div', { class: 'mono path-box' }, entry.path),
      extra,
    );
    const ok = await modal({ title: '删除确认', danger: true, confirmText: '删除', body });
    if (ok !== true) return;
    const recursive = !!(recBox && recBox.checked);
    try {
      await ws.req(deviceId, 'file.delete', { path: entry.path, recursive }, { timeoutMs: 90000 });
      toast('已删除：' + entry.name, 'success');
      await loadList(cwd);
    } catch (e) {
      toast('删除失败：' + errorText(e), 'error');
      if (e && e.code === 'E_NOT_EMPTY') {
        toast('目录非空：再次点击「删除」并勾选「递归删除目录及其内容」即可', 'info', 5000);
      }
    }
  }

  async function downloadEntry(entry) {
    if (entry.type === 'dir') { toast('目录不能直接下载', 'info'); return; }
    // 先 stat 校验存在/可读，避免浏览器下载到 JSON 错误页
    try {
      await ws.req(deviceId, 'file.stat', { path: entry.path }, { timeoutMs: 20000 });
    } catch (e) {
      toast('无法下载：' + errorText(e), 'error');
      return;
    }
    const a = document.createElement('a');
    a.href = downloadUrl(deviceId, entry.path);
    a.download = entry.name || 'download.bin';
    a.style.display = 'none';
    document.body.appendChild(a);
    a.click();
    a.remove();
    toast('已开始下载：' + entry.name + '（由浏览器负责保存与进度显示）', 'info');
  }

  function onFilesPicked() {
    const files = Array.from(fileInput.files || []);
    fileInput.value = '';
    for (const file of files) startUpload(file);
  }

  function startUpload(file) {
    if (!ws.isOpen()) { toast('控制台连接已断开，请等待重连后再试', 'error'); return; }
    if (!file.name) { toast('文件名非法', 'error'); return; }
    const targetPath = joinPath(cwd, file.name);
    const job = {
      id: 'u' + (++uploadSeq), name: file.name, path: targetPath,
      loaded: 0, total: file.size, status: 'running', error: '', xhr: null,
    };
    localUploads.unshift(job);
    while (localUploads.length > MAX_LOCAL_UPLOADS) localUploads.pop();
    renderTransfers();

    let xhr;
    try {
      xhr = new XMLHttpRequest();
    } catch (e) {
      job.status = 'failed';
      job.error = '浏览器不支持 XMLHttpRequest';
      renderTransfers();
      return;
    }
    job.xhr = xhr;
    xhr.open('POST', uploadUrl(deviceId, targetPath, { overwrite: true }));
    xhr.setRequestHeader('X-Requested-With', 'AndroidHelpConsole');
    xhr.upload.onprogress = (e) => {
      if (e.lengthComputable) {
        job.loaded = e.loaded;
        if (e.total) job.total = e.total;
        renderTransfers();
      }
    };
    xhr.onload = () => {
      let data = null;
      try { data = JSON.parse(xhr.responseText); } catch (e) { data = null; }
      if (xhr.status === 200 && data && data.ok) {
        job.loaded = job.total;
        job.status = 'done';
        job.error = '';
        toast('上传成功：' + job.name, 'success');
        if (loadedOnce) loadList(cwd);
      } else {
        job.status = 'failed';
        job.error = (data && data.error && data.error.message) || ('上传失败（HTTP ' + xhr.status + '）');
        toast(job.name + '：' + job.error, 'error', 5000);
      }
      job.xhr = null;
      renderTransfers();
    };
    xhr.onerror = () => {
      if (job.status !== 'cancelled') {
        job.status = 'failed';
        job.error = '网络错误或服务端不可达';
        toast('上传失败：' + job.name + '（' + job.error + '）', 'error');
      }
      job.xhr = null;
      renderTransfers();
    };
    xhr.onabort = () => {
      job.status = 'cancelled';
      job.error = '已取消';
      job.xhr = null;
      renderTransfers();
    };
    try {
      xhr.send(file);
    } catch (e) {
      job.status = 'failed';
      job.error = '发送失败：' + errorText(e);
      renderTransfers();
    }
  }

  function onShow() {
    if (!ws.isOpen()) return;
    if (!loadedOnce || (Date.now() - lastLoadedAt > 30000 && !loading)) {
      loadList(cwd);
    } else {
      render();
    }
  }

  function onHide() { /* 保持当前目录与进行中的上传 */ }

  function unmount() {
    for (const off of offs) { try { off(); } catch (e) { /* ignore */ } }
    offs.length = 0;
    for (const job of localUploads) {
      if (job.status === 'running' && job.xhr) {
        try { job.xhr.abort(); } catch (e) { /* ignore */ }
      }
    }
    clear(root);
    root = null;
  }

  return { mount, onShow, onHide, unmount };
}