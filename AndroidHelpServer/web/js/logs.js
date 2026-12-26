// logs.js —— 操作日志页：时间 / 操作 / 设备 / 结果 / 详情，支持按设备与类型筛选、实时刷新

import { h, clear, toast, errorText, formatTime, ACTION_LABELS, actionLabel } from './ui.js';
import { getLogs } from './api.js';

export function createLogsView(container, ctx) {
  const ws = ctx.ws;
  clear(container);
  const root = h('div', { class: 'page logs-page' });
  container.appendChild(root);

  let disposed = false;
  let loading = false;
  let logs = [];
  let filterDevice = '';
  let filterAction = '';
  let reloadTimer = null;

  const deviceSelect = h('select', { class: 'input input-sm' });
  const actionSelect = h('select', { class: 'input input-sm' },
    h('option', { value: '' }, '全部类型'),
    ...Object.entries(ACTION_LABELS).map(([code, label]) => h('option', { value: code }, `${label}（${code}）`)),
  );
  deviceSelect.addEventListener('change', () => { filterDevice = deviceSelect.value; load(); });
  actionSelect.addEventListener('change', () => { filterAction = actionSelect.value; load(); });
  const refreshBtn = h('button', { class: 'btn btn-sm', onclick: () => load() }, '刷新');
  const countEl = h('span', { class: 'hint' });
  const tableWrap = h('div', { class: 'logs-table-wrap' });

  root.appendChild(h('div', { class: 'page-head' },
    h('div', { class: 'page-title' }, '操作日志'),
    h('div', { class: 'page-sub' }, '记录登录、设备上下线、终端、投屏、文件、应用、设置等关键操作，持久化保存在 SQLite 中。'),
  ));
  root.appendChild(h('div', { class: 'logs-toolbar' },
    h('label', { class: 'inline-field' }, h('span', { class: 'muted' }, '设备'), deviceSelect),
    h('label', { class: 'inline-field' }, h('span', { class: 'muted' }, '类型'), actionSelect),
    refreshBtn,
    h('span', { class: 'flex-spacer' }),
    countEl,
  ));
  root.appendChild(tableWrap);

  function fillDeviceOptions() {
    const devices = ctx.getDevices ? ctx.getDevices() : [];
    const prev = filterDevice;
    clear(deviceSelect);
    deviceSelect.appendChild(h('option', { value: '' }, '全部设备'));
    for (const d of devices) {
      deviceSelect.appendChild(h('option', { value: d.id }, `${d.name || d.model || d.id}${d.online ? '（在线）' : ''}`));
    }
    // 若之前选中的设备已不在列表，保留一个选项避免筛选丢失
    if (prev && !devices.some((d) => d.id === prev)) {
      deviceSelect.appendChild(h('option', { value: prev }, prev));
    }
    deviceSelect.value = prev;
  }

  async function load() {
    if (disposed || loading) return;
    loading = true;
    refreshBtn.disabled = true;
    try {
      fillDeviceOptions();
      const res = await getLogs({ limit: 300, deviceId: filterDevice, action: filterAction });
      if (disposed) return;
      logs = Array.isArray(res.logs) ? res.logs : [];
      render();
    } catch (e) {
      if (!disposed) toast('读取操作日志失败：' + errorText(e), 'error');
    } finally {
      loading = false;
      refreshBtn.disabled = false;
    }
  }

  function render() {
    clear(tableWrap);
    if (countEl) countEl.textContent = `共 ${logs.length} 条（最多显示最近 300 条）`;
    if (logs.length === 0) {
      tableWrap.appendChild(h('div', { class: 'empty-state' }, loading ? '正在读取日志…' : '暂无操作日志'));
      return;
    }
    const thead = h('thead', null, h('tr', null,
      h('th', { class: 'col-time' }, '时间'), h('th', null, '操作'), h('th', null, '设备'), h('th', null, '结果'), h('th', null, '详情'),
    ));
    const tbody = h('tbody');
    for (const e of logs) {
      const resultCls = e.result === '成功' ? 'badge badge-green'
        : (e.result === '失败' ? 'badge badge-red'
          : (e.result === '开始' || e.result === '退出' || e.result === '离线' ? 'badge badge-gray' : 'badge badge-blue'));
      tbody.appendChild(h('tr', null,
        h('td', { class: 'col-time mono' }, formatTime(e.ts)),
        h('td', { title: e.action }, actionLabel(e.action)),
        h('td', { title: e.deviceId || '' }, e.deviceName || '—'),
        h('td', null, h('span', { class: resultCls }, e.result || '—')),
        h('td', { class: 'col-detail break' }, e.detail || ''),
      ));
    }
    tableWrap.appendChild(h('table', { class: 'table logs-table' }, thead, tbody));
  }

  const off = ws.on('log', () => {
    if (disposed) return;
    if (reloadTimer) clearTimeout(reloadTimer);
    reloadTimer = setTimeout(() => { reloadTimer = null; load(); }, 600);
  });

  load();

  return function cleanup() {
    disposed = true;
    if (reloadTimer) clearTimeout(reloadTimer);
    try { off(); } catch (e) { /* ignore */ }
  };
}