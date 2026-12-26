// ui.js —— 通用 DOM 辅助、toast、模态框、格式化与 Base64 工具（全部使用 textContent，天然防 XSS）

/** 创建 DOM 元素：h('div', {class:'x', onclick: fn, title:'t'}, child1, 'text', ...) */
export function h(tag, props, ...children) {
  const el = document.createElement(tag);
  if (props) {
    for (const [k, v] of Object.entries(props)) {
      if (v === null || v === undefined || v === false) continue;
      if (k === 'class') el.className = v;
      else if (k === 'dataset') Object.assign(el.dataset, v);
      else if (k === 'style' && typeof v === 'object') Object.assign(el.style, v);
      else if (k.startsWith('on') && typeof v === 'function') el.addEventListener(k.slice(2), v);
      else if (k === 'value' || k === 'checked' || k === 'disabled' || k === 'selected' || k === 'readOnly') el[k] = v;
      else if (k === 'htmlFor') el.htmlFor = v;
      else el.setAttribute(k, v === true ? '' : String(v));
    }
  }
  appendChildren(el, children);
  return el;
}

function appendChildren(el, children) {
  for (const c of children) {
    if (c === null || c === undefined || c === false) continue;
    if (Array.isArray(c)) appendChildren(el, c);
    else if (c instanceof Node) el.appendChild(c);
    else el.appendChild(document.createTextNode(String(c)));
  }
}

export function clear(el) {
  while (el.firstChild) el.removeChild(el.firstChild);
  return el;
}

export function basename(p) {
  if (!p) return '';
  const s = String(p).replace(/\/+$/, '');
  const i = s.lastIndexOf('/');
  return i >= 0 ? s.slice(i + 1) : s;
}

export function dirname(p) {
  if (!p) return '/';
  const s = String(p).replace(/\/+$/, '');
  if (s === '' || s === '/') return '/';
  const i = s.lastIndexOf('/');
  if (i <= 0) return '/';
  return s.slice(0, i);
}

export function joinPath(dir, name) {
  if (!dir || dir === '/') return '/' + name;
  return dir.replace(/\/+$/, '') + '/' + name;
}

// ---------------------------------------------------------------------------
// 格式化
// ---------------------------------------------------------------------------

export function formatBytes(n) {
  if (n === null || n === undefined || isNaN(n)) return '-';
  n = Number(n);
  if (n < 0) return '-';
  if (n < 1024) return `${n} B`;
  const units = ['KB', 'MB', 'GB', 'TB', 'PB'];
  let v = n;
  for (let i = 0; i < units.length; i++) {
    v /= 1024;
    if (v < 1024 || i === units.length - 1) {
      return `${v >= 100 ? v.toFixed(0) : v.toFixed(1)} ${units[i]}`;
    }
  }
  return `${n} B`;
}

function pad2(n) { return String(n).padStart(2, '0'); }

export function formatTime(ms, withSeconds = true) {
  if (!ms) return '-';
  const d = new Date(Number(ms));
  if (isNaN(d.getTime())) return '-';
  const base = `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())} ${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
  return withSeconds ? `${base}:${pad2(d.getSeconds())}` : base;
}

export function formatRelative(ms) {
  if (!ms) return '-';
  const diff = Date.now() - Number(ms);
  if (diff < 0) return '刚刚';
  const sec = Math.floor(diff / 1000);
  if (sec < 10) return '刚刚';
  if (sec < 60) return `${sec} 秒前`;
  const min = Math.floor(sec / 60);
  if (min < 60) return `${min} 分钟前`;
  const hr = Math.floor(min / 60);
  if (hr < 24) return `${hr} 小时前`;
  const day = Math.floor(hr / 24);
  if (day < 30) return `${day} 天前`;
  return formatTime(ms, false);
}

export function formatDuration(sec) {
  if (sec === null || sec === undefined) return '-';
  sec = Math.floor(Number(sec));
  const d = Math.floor(sec / 86400);
  const h = Math.floor((sec % 86400) / 3600);
  const m = Math.floor((sec % 3600) / 60);
  const s = sec % 60;
  const parts = [];
  if (d) parts.push(`${d} 天`);
  if (h) parts.push(`${h} 小时`);
  if (m) parts.push(`${m} 分`);
  if (!d && !h) parts.push(`${s} 秒`);
  return parts.join(' ');
}

export function clamp01(v) {
  if (typeof v !== 'number' || isNaN(v)) return 0;
  return Math.max(0, Math.min(1, v));
}

export function round4(v) { return Math.round(v * 10000) / 10000; }

// ---------------------------------------------------------------------------
// Base64（Uint8Array ↔ string）
// ---------------------------------------------------------------------------

export function bytesToB64(bytes) {
  let binary = '';
  const chunk = 0x8000;
  for (let i = 0; i < bytes.length; i += chunk) {
    binary += String.fromCharCode.apply(null, bytes.subarray(i, i + chunk));
  }
  return btoa(binary);
}

export function b64ToBytes(b64) {
  const binary = atob(b64);
  const out = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) out[i] = binary.charCodeAt(i);
  return out;
}

export function bytesToHex(bytes) {
  let s = '';
  for (let i = 0; i < bytes.length; i++) s += bytes[i].toString(16).padStart(2, '0');
  return s;
}

// ---------------------------------------------------------------------------
// Toast
// ---------------------------------------------------------------------------

function toastRoot() {
  let root = document.getElementById('toast-root');
  if (!root) {
    root = document.createElement('div');
    root.id = 'toast-root';
    root.className = 'toast-root';
    document.body.appendChild(root);
  }
  return root;
}

export function toast(message, type = 'info', timeoutMs = 3800) {
  const root = toastRoot();
  const el = h('div', { class: `toast toast-${type}` }, String(message ?? ''));
  root.appendChild(el);
  // 最多保留 6 条
  while (root.children.length > 6) root.removeChild(root.firstChild);
  const remove = () => {
    el.classList.add('toast-hide');
    setTimeout(() => el.remove(), 220);
  };
  const timer = setTimeout(remove, timeoutMs);
  el.addEventListener('click', () => { clearTimeout(timer); remove(); });
  return el;
}

// ---------------------------------------------------------------------------
// 模态框
// ---------------------------------------------------------------------------

export function modal({ title, body, confirmText = '确定', cancelText = '取消', danger = false, onConfirm, hideCancel = false }) {
  return new Promise((resolve) => {
    const root = document.getElementById('modal-root') || document.body;
    const overlay = h('div', { class: 'modal-overlay' });
    const close = (result) => {
      document.removeEventListener('keydown', onKey);
      overlay.remove();
      resolve(result);
    };
    const onKey = (e) => { if (e.key === 'Escape') close(null); };
    document.addEventListener('keydown', onKey);

    const confirmBtn = h('button', {
      class: `btn ${danger ? 'btn-danger' : 'btn-primary'}`,
      onclick: async () => {
        if (onConfirm) {
          confirmBtn.disabled = true;
          try {
            const r = await onConfirm();
            close(r === undefined ? true : r);
          } catch (e) {
            confirmBtn.disabled = false;
            showModalError(errorBox, e);
          }
        } else close(true);
      },
    }, confirmText);
    const cancelBtn = hideCancel ? null : h('button', { class: 'btn', onclick: () => close(null) }, cancelText);
    const errorBox = h('div', { class: 'modal-error hidden' });
    const dialog = h('div', { class: `modal ${danger ? 'modal-danger' : ''}`, role: 'dialog', 'aria-modal': 'true' },
      h('div', { class: 'modal-title' }, title || ''),
      h('div', { class: 'modal-body' }, body),
      errorBox,
      h('div', { class: 'modal-actions' }, cancelBtn, confirmBtn),
    );
    overlay.appendChild(dialog);
    overlay.addEventListener('mousedown', (e) => { if (e.target === overlay) close(null); });
    root.appendChild(overlay);
    const firstInput = dialog.querySelector('input, textarea, select');
    if (firstInput) setTimeout(() => firstInput.focus(), 30);
    else setTimeout(() => confirmBtn.focus(), 30);
  });
}

function showModalError(box, e) {
  box.textContent = errorText(e);
  box.classList.remove('hidden');
}

export function errorText(e) {
  if (!e) return '未知错误';
  if (typeof e === 'string') return e;
  if (e.message && e.code && !String(e.message).includes(e.code)) return `${e.message}（${e.code}）`;
  return e.message || e.code || String(e);
}

export async function confirmModal(message, { title = '请确认', confirmText = '确定', danger = false, bodyExtra = null } = {}) {
  const body = h('div', null, h('div', { class: 'modal-message' }, String(message)));
  if (bodyExtra) body.appendChild(bodyExtra);
  const r = await modal({ title, body, confirmText, danger });
  return r === true;
}

export async function promptModal({ title, label, value = '', placeholder = '', hint = '', confirmText = '确定', validate = null }) {
  const input = h('input', { class: 'input', type: 'text', value, placeholder });
  const hintEl = h('div', { class: 'modal-hint' }, hint || '');
  const body = h('div', null, label ? h('label', { class: 'field-label' }, label) : null, input, hintEl);
  const result = await modal({
    title, body, confirmText,
    onConfirm: () => {
      const v = input.value.trim();
      if (!v) { showModalError(hintEl, '内容不能为空'); hintEl.classList.add('field-error'); return false; }
      if (validate) {
        const msg = validate(v);
        if (msg) { showModalError(hintEl, msg); hintEl.classList.add('field-error'); return false; }
      }
      return v;
    },
  });
  if (result && typeof result === 'object') return result; // 兼容 onConfirm 返回对象的情况
  return typeof result === 'string' ? result : null;
}

export function debounce(fn, ms = 150) {
  let t = null;
  return (...args) => {
    if (t) clearTimeout(t);
    t = setTimeout(() => { t = null; fn(...args); }, ms);
  };
}

export function escapeHtml(s) {
  return String(s ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
}

export async function copyText(text) {
  try {
    if (navigator.clipboard && window.isSecureContext) {
      await navigator.clipboard.writeText(text);
      return true;
    }
  } catch (e) { /* fall through */ }
  try {
    const ta = document.createElement('textarea');
    ta.value = text;
    ta.style.position = 'fixed';
    ta.style.left = '-9999px';
    document.body.appendChild(ta);
    ta.focus();
    ta.select();
    const ok = document.execCommand('copy');
    ta.remove();
    return ok;
  } catch (e) {
    return false;
  }
}

export const PRIVILEGE_META = {
  root: { label: 'Root', cls: 'green' },
  shizuku: { label: 'Shizuku', cls: 'blue' },
  none: { label: '未授权', cls: 'orange' },
};

export function privilegeBadge(mode) {
  const m = PRIVILEGE_META[mode] || { label: mode || '未知', cls: 'gray' };
  return h('span', { class: `badge badge-${m.cls}` }, m.label);
}

export const ACTION_LABELS = {
  'auth.init': '初始化',
  'auth.login': '登录',
  'auth.logout': '退出登录',
  'device.connect': '设备连接',
  'device.disconnect': '设备离线',
  'terminal.open': '打开终端',
  'terminal.close': '关闭终端',
  'terminal.resize': '终端调整大小',
  'terminal.exit': '终端退出',
  'screen.start': '开始投屏',
  'screen.stop': '停止投屏',
  'screen.config': '投屏配置变化',
  'file.upload': '上传文件',
  'file.download': '下载文件',
  'file.mkdir': '新建文件夹',
  'file.rename': '重命名',
  'file.delete': '删除文件',
  'app.install': '安装应用',
  'app.launch': '启动应用',
  'app.forceStop': '强行停止应用',
  'app.uninstall': '卸载应用',
  'app.setEnabled': '启用/停用应用',
  'input.key': '远程按键',
  'settings.password': '修改密码',
  'settings.session_ttl': '修改会话时长',
  'settings.device_token': '重新生成设备 Token',
};

export function actionLabel(action) {
  return ACTION_LABELS[action] || action || '-';
}