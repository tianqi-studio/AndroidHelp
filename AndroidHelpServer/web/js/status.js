// status.js —— 设备状态标签页：设备信息卡 + 电量/CPU/内存/存储/网络/屏幕实时数据 + canvas 迷你折线图

import { h, clear, formatBytes, formatTime, formatDuration, formatRelative, privilegeBadge } from './ui.js';

const MAX_SAMPLES = 60;

export function createStatusTab(ctx) {
  const ws = ctx.ws;
  const deviceId = ctx.deviceId;

  let root = null;
  let infoEl = null, metricsEl = null, updatedEl = null;
  let cpuCanvas = null, memCanvas = null;
  let status = null;
  let lastStatusAt = 0;
  let visible = false;
  let pollTimer = null;
  let requesting = false;
  let resizeTimer = null;
  const samples = [];
  const offs = [];

  function mount(container) {
    root = container;
    clear(root);

    infoEl = h('div', { class: 'card status-info' });
    updatedEl = h('span', { class: 'hint' }, '尚未收到状态数据');
    metricsEl = h('div', { class: 'metrics-grid' });

    cpuCanvas = h('canvas', { class: 'mini-chart' });
    memCanvas = h('canvas', { class: 'mini-chart' });
    const chartsEl = h('div', { class: 'charts-grid' },
      h('div', { class: 'card chart-card' },
        h('div', { class: 'card-title' }, 'CPU 使用率（最近 60 次上报，%）'), cpuCanvas),
      h('div', { class: 'card chart-card' },
        h('div', { class: 'card-title' }, '内存使用率（最近 60 次上报，%）'), memCanvas),
    );

    root.appendChild(h('div', { class: 'status-head' },
      h('div', { class: 'section-title' }, '设备信息'),
      updatedEl,
    ));
    root.appendChild(infoEl);
    root.appendChild(h('div', { class: 'section-title', style: { marginTop: '14px' } }, '实时状态'));
    root.appendChild(metricsEl);
    root.appendChild(chartsEl);

    offs.push(ws.on('status', (ev) => {
      if (!ev || ev.deviceId !== deviceId) return;
      applyStatus(ev.status, Date.now());
    }));
    offs.push(ws.on('watch', (ev) => {
      if (!ev || ev.deviceId !== deviceId) return;
      if (ev.status) applyStatus(ev.status, ev.statusAt || Date.now());
      renderInfo();
    }));
    offs.push(ws.on('device', (ev) => {
      if (ev && ev.device && ev.device.id === deviceId) renderInfo();
    }));
    offs.push(ws.on('open', () => { if (visible) requestStatus(); }));

    window.addEventListener('resize', onResize);
    renderInfo();
    const d = ctx.getDevice && ctx.getDevice();
    if (d && d.status) applyStatus(d.status, d.statusAt || Date.now());
    renderMetrics();
    drawCharts();
  }

  const onResize = () => {
    if (resizeTimer) clearTimeout(resizeTimer);
    resizeTimer = setTimeout(() => { drawCharts(); }, 120);
  };

  // ------------------------------------------------------------------
  // 设备信息卡
  // ------------------------------------------------------------------

  function renderInfo() {
    if (!infoEl) return;
    clear(infoEl);
    const d = ctx.getDevice && ctx.getDevice();
    if (!d) { infoEl.appendChild(h('div', { class: 'empty-state' }, '设备不存在')); return; }
    const kv = (k, v) => h('div', { class: 'kv' }, h('div', { class: 'kv-k' }, k), h('div', { class: 'kv-v' }, v));
    const grid = h('div', { class: 'kv-grid' },
      kv('设备名称', d.name || '-'),
      kv('在线状态', d.online ? h('span', { class: 'badge badge-green' }, '在线') : h('span', { class: 'badge badge-gray' }, '离线')),
      kv('型号', d.model || '-'),
      kv('厂商 / 品牌', `${d.manufacturer || '-'} / ${d.brand || '-'}`),
      kv('Android 版本', `${d.androidVersion || '-'}（API ${d.sdkInt || '-'}）`),
      kv('客户端版本', `${d.appVersion || '-'}${d.appVersionCode ? '（' + d.appVersionCode + '）' : ''}`),
      kv('权限模式', h('span', null, privilegeBadge(d.privilegeMode), ' ', h('span', { class: 'hint' }, d.privilegeSummary || ''))),
      kv('屏幕分辨率', d.screen ? `${d.screen.width}×${d.screen.height} · ${d.screen.densityDpi} dpi · 旋转 ${d.screen.rotation}` : '-'),
      kv('内核版本', d.kernelVersion || '-'),
      kv('能力', Array.isArray(d.capabilities) && d.capabilities.length ? d.capabilities.join(', ') : '-'),
      kv('语言', d.locale || '-'),
      kv('连接来源', d.remoteAddr || '-'),
      kv('本次连接时间', d.connectedAt ? formatTime(d.connectedAt) : '-'),
      kv('最后在线', d.lastOnlineAt ? `${formatTime(d.lastOnlineAt)}（${formatRelative(d.lastOnlineAt)}）` : '-'),
    );
    infoEl.appendChild(grid);
  }

  // ------------------------------------------------------------------
  // 实时指标
  // ------------------------------------------------------------------

  function memPercent(st) {
    if (st.memory && typeof st.memory.usagePercent === 'number') return st.memory.usagePercent;
    const m = st.memory || {};
    if (m.totalBytes > 0) return ((m.usedBytes || 0) / m.totalBytes) * 100;
    return null;
  }

  function bar(percent, cls = '') {
    const p = Math.max(0, Math.min(100, Number(percent) || 0));
    return h('div', { class: 'progress' }, h('div', { class: `progress-inner ${cls}`, style: { width: `${p}%` } }));
  }

  function percentText(v) {
    if (v === null || v === undefined || isNaN(v)) return '—';
    return Number(v).toFixed(1) + '%';
  }

  function healthLabel(h0) {
    return ({
      unknown: '未知', good: '良好', overheat: '过热', dead: '损坏', over_voltage: '过压', cold: '过冷', failure: '故障',
    })[h0] || h0 || '未知';
  }

  function pluggedLabel(p) {
    return ({ ac: '电源适配器', usb: 'USB', wireless: '无线充电', dock: '底座', none: '未连接' })[p] || p || '未连接';
  }

  function netTypeLabel(t) {
    return ({ wifi: 'Wi-Fi', cellular: '移动网络', ethernet: '以太网', vpn: 'VPN', other: '其它', none: '无' })[t] || t || '未知';
  }

  function card(title, bigEl, rows) {
    return h('div', { class: 'card metric-card' },
      h('div', { class: 'metric-title' }, title),
      bigEl ? h('div', { class: 'metric-big' }, bigEl) : null,
      rows ? h('div', { class: 'metric-rows' }, rows.map((r) => (Array.isArray(r)
        ? h('div', { class: 'metric-row' }, h('span', { class: 'muted' }, r[0]), h('span', null, r[1]))
        : r))) : null,
    );
  }

  function renderMetrics() {
    if (!metricsEl) return;
    clear(metricsEl);
    const st = status;
    if (!st) {
      metricsEl.appendChild(h('div', { class: 'empty-state' }, '等待设备上报状态…（设备连接后会自动周期上报）'));
      return;
    }
    const b = st.battery || {};
    const c = st.cpu || {};
    const m = st.memory || {};
    const s = st.storage || {};
    const n = st.network || {};
    const scr = st.screen || {};
    const mp = memPercent(st);

    metricsEl.appendChild(card('电量',
      h('span', null, `${b.percent ?? '-'}% `, b.charging ? h('span', { class: 'badge badge-green' }, '充电中') : h('span', { class: 'badge badge-gray' }, '未充电')),
      [
        ['供电方式', pluggedLabel(b.plugged)],
        ['温度', b.temperatureC !== undefined && b.temperatureC !== null ? Number(b.temperatureC).toFixed(1) + ' ℃' : '—'],
        ['电压', b.voltageMv !== undefined && b.voltageMv !== null ? b.voltageMv + ' mV' : '—'],
        ['电池健康', healthLabel(b.health)],
      ]));

    metricsEl.appendChild(card('CPU',
      c.usagePercent !== undefined && c.usagePercent !== null ? percentText(c.usagePercent) : h('span', { class: 'muted', style: { fontSize: '16px' } }, '首次采样中…'),
      [
        ['核心数', c.cores ?? '—'],
        ['负载 1 / 5 / 15 分钟', `${c.load1 ?? '—'} / ${c.load5 ?? '—'} / ${c.load15 ?? '—'}`],
      ]));

    metricsEl.appendChild(card('内存', percentText(mp),
      [
        bar(mp, (mp || 0) > 85 ? 'progress-warn' : ''),
        ['已用', formatBytes(m.usedBytes)],
        ['可用', formatBytes(m.availableBytes)],
        ['总计', formatBytes(m.totalBytes)],
      ]));

    metricsEl.appendChild(card('存储（/data）', percentText(s.usagePercent),
      [
        bar(s.usagePercent, (s.usagePercent || 0) > 85 ? 'progress-warn' : ''),
        ['已用', formatBytes(s.usedBytes)],
        ['可用', formatBytes(s.freeBytes)],
        ['总计', formatBytes(s.totalBytes)],
      ]));

    metricsEl.appendChild(card('网络',
      n.connected ? h('span', { class: 'badge badge-green' }, '已连接') : h('span', { class: 'badge badge-gray' }, '未连接'),
      [
        ['类型', netTypeLabel(n.type)],
        ['IPv4', Array.isArray(n.ipv4) && n.ipv4.length ? n.ipv4.join(', ') : '—'],
        ['IPv6', Array.isArray(n.ipv6) && n.ipv6.length ? n.ipv6.join(', ') : '—'],
      ]));

    metricsEl.appendChild(card('屏幕',
      scr.on ? h('span', { class: 'badge badge-green' }, '亮屏') : h('span', { class: 'badge badge-gray' }, '息屏'),
      [
        ['锁屏状态', scr.locked ? '已锁屏' : '未锁屏'],
        ['旋转', `${scr.rotation ?? '-'}（${(scr.rotation || 0) * 90}°）`],
        ['分辨率', `${scr.width ?? '-'}×${scr.height ?? '-'}`],
      ]));

    metricsEl.appendChild(card('运行信息', formatDuration(st.uptimeSeconds),
      [
        ['型号', st.model || '-'],
        ['Android', `${st.androidVersion || '-'}（API ${st.sdkInt ?? '-'}）`],
        ['权限模式', st.privilegeMode || '-'],
        ['采集时间', st.timestamp ? formatTime(st.timestamp) : '-'],
      ]));
  }

  function applyStatus(st, at) {
    if (!st || typeof st !== 'object') return;
    status = st;
    lastStatusAt = at || Date.now();
    const cpuVal = st.cpu && typeof st.cpu.usagePercent === 'number' ? st.cpu.usagePercent : null;
    const memVal = typeof memPercent(st) === 'number' ? memPercent(st) : null;
    samples.push({ t: lastStatusAt, cpu: cpuVal, mem: memVal });
    while (samples.length > MAX_SAMPLES) samples.shift();
    renderMetrics();
    drawCharts();
    if (updatedEl) updatedEl.textContent = `最后更新：${formatTime(lastStatusAt)}`;
  }

  // ------------------------------------------------------------------
  // 迷你折线图（手写 canvas）
  // ------------------------------------------------------------------

  function drawChart(canvas, key, color, label) {
    if (!canvas) return;
    const dpr = window.devicePixelRatio || 1;
    const cssW = Math.max(260, canvas.clientWidth || canvas.parentElement?.clientWidth || 420);
    const cssH = 150;
    if (canvas.width !== Math.round(cssW * dpr) || canvas.height !== Math.round(cssH * dpr)) {
      canvas.width = Math.round(cssW * dpr);
      canvas.height = Math.round(cssH * dpr);
    }
    const c = canvas.getContext('2d');
    c.setTransform(dpr, 0, 0, dpr, 0, 0);
    c.clearRect(0, 0, cssW, cssH);

    const padL = 38, padR = 12, padT = 10, padB = 20;
    const w = cssW - padL - padR;
    const hgt = cssH - padT - padB;

    // 网格与 Y 轴刻度
    c.font = '11px "Segoe UI", "Microsoft YaHei", sans-serif';
    c.textBaseline = 'middle';
    c.lineWidth = 1;
    for (let i = 0; i <= 4; i++) {
      const y = padT + (hgt * i) / 4;
      const val = 100 - i * 25;
      c.strokeStyle = '#e5e7eb';
      c.beginPath();
      c.moveTo(padL, y + 0.5);
      c.lineTo(padL + w, y + 0.5);
      c.stroke();
      c.fillStyle = '#9ca3af';
      c.textAlign = 'right';
      c.fillText(val + '%', padL - 6, y);
    }
    // X 轴提示
    c.fillStyle = '#9ca3af';
    c.textAlign = 'left';
    c.fillText('较早', padL, cssH - 8);
    c.textAlign = 'right';
    c.fillText('最新', padL + w, cssH - 8);

    const pts = samples.filter((s) => typeof s[key] === 'number');
    if (pts.length === 0) {
      c.fillStyle = '#9ca3af';
      c.textAlign = 'center';
      c.textBaseline = 'middle';
      c.font = '13px "Segoe UI", "Microsoft YaHei", sans-serif';
      c.fillText('暂无数据（等待设备上报）', padL + w / 2, padT + hgt / 2);
      return;
    }

    const coords = pts.map((s, i) => {
      const x = pts.length === 1 ? padL + w : padL + (w * i) / (pts.length - 1);
      const v = Math.max(0, Math.min(100, Number(s[key])));
      const y = padT + hgt - (hgt * v) / 100;
      return [x, y];
    });

    // 填充渐变
    const grad = c.createLinearGradient(0, padT, 0, padT + hgt);
    grad.addColorStop(0, color + '55');
    grad.addColorStop(1, color + '05');
    c.beginPath();
    c.moveTo(coords[0][0], padT + hgt);
    for (const [x, y] of coords) c.lineTo(x, y);
    c.lineTo(coords[coords.length - 1][0], padT + hgt);
    c.closePath();
    c.fillStyle = grad;
    c.fill();

    // 折线
    c.beginPath();
    coords.forEach(([x, y], i) => { if (i === 0) c.moveTo(x, y); else c.lineTo(x, y); });
    c.strokeStyle = color;
    c.lineWidth = 2;
    c.lineJoin = 'round';
    c.stroke();

    // 最新点与数值
    const [lx, ly] = coords[coords.length - 1];
    c.beginPath();
    c.arc(lx, ly, 3.5, 0, Math.PI * 2);
    c.fillStyle = color;
    c.fill();
    c.fillStyle = '#111827';
    c.font = '600 12px "Segoe UI", "Microsoft YaHei", sans-serif';
    c.textBaseline = 'bottom';
    const txt = `${label} ${Number(pts[pts.length - 1][key]).toFixed(1)}%`;
    const tw = c.measureText(txt).width;
    let tx = lx - tw - 8;
    if (tx < padL) tx = padL + 4;
    let ty = ly - 8;
    if (ty < padT + 14) ty = ly + 18;
    c.textAlign = 'left';
    c.fillText(txt, tx, ty);
  }

  function drawCharts() {
    drawChart(cpuCanvas, 'cpu', '#2563eb', 'CPU');
    drawChart(memCanvas, 'mem', '#16a34a', '内存');
  }

  // ------------------------------------------------------------------
  // 周期刷新
  // ------------------------------------------------------------------

  async function requestStatus() {
    if (requesting || !ws.isOpen()) return;
    requesting = true;
    try {
      const res = await ws.req(deviceId, 'device.status.get', {}, { timeoutMs: 20000 });
      if (res && typeof res === 'object') applyStatus(res, Date.now());
    } catch (e) {
      /* 周期刷新失败不弹窗，等待下一次 */
    } finally {
      requesting = false;
    }
  }

  function startPolling() {
    stopPolling();
    pollTimer = setInterval(() => {
      if (!visible) return;
      if (ws.isOpen() && Date.now() - lastStatusAt > 12000) requestStatus();
    }, 5000);
  }

  function stopPolling() {
    if (pollTimer) { clearInterval(pollTimer); pollTimer = null; }
  }

  function onShow() {
    visible = true;
    const d = ctx.getDevice && ctx.getDevice();
    if (d && d.status && (!status || (d.statusAt || 0) > lastStatusAt)) {
      applyStatus(d.status, d.statusAt || Date.now());
    } else {
      renderInfo();
      renderMetrics();
      drawCharts();
    }
    startPolling();
    if (ws.isOpen() && Date.now() - lastStatusAt > 6000) requestStatus();
  }

  function onHide() {
    visible = false;
    stopPolling();
  }

  function unmount() {
    visible = false;
    stopPolling();
    for (const off of offs) { try { off(); } catch (e) { /* ignore */ } }
    offs.length = 0;
    window.removeEventListener('resize', onResize);
    if (resizeTimer) clearTimeout(resizeTimer);
    clear(root);
    root = null;
  }

  return { mount, onShow, onHide, unmount };
}