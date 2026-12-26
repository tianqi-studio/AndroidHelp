// api.js —— HTTP API 封装（统一附加防 CSRF 自定义头，统一错误结构）

export class ApiError extends Error {
  constructor(code, message, status, retryAfterSeconds = 0) {
    super(message || code || '请求失败');
    this.name = 'ApiError';
    this.code = code || 'E_UNKNOWN';
    this.status = status || 0;
    this.retryAfterSeconds = retryAfterSeconds || 0;
  }
}

const CSRF_HEADERS = { 'X-Requested-With': 'AndroidHelpConsole' };

export async function apiFetch(path, { method = 'GET', body, headers = {}, signal, notifyUnauthorized = true } = {}) {
  const opts = { method, credentials: 'same-origin', headers: { ...CSRF_HEADERS, ...headers }, signal };
  if (body !== undefined) {
    if (body instanceof FormData || body instanceof Blob || typeof body === 'string') {
      opts.body = body;
    } else {
      opts.headers['Content-Type'] = 'application/json';
      opts.body = JSON.stringify(body);
    }
  }
  let res;
  try {
    res = await fetch(path, opts);
  } catch (e) {
    if (e && e.name === 'AbortError') throw e;
    throw new ApiError('E_NETWORK', '无法连接服务端，请确认服务端仍在运行', 0);
  }
  let data = null;
  const ct = res.headers.get('Content-Type') || '';
  if (ct.includes('application/json')) {
    try { data = await res.json(); } catch (e) { data = null; }
  }
  if (res.status === 401 && notifyUnauthorized && !path.startsWith('/api/login') && !path.startsWith('/api/status')) {
    window.dispatchEvent(new CustomEvent('ah:unauthorized'));
  }
  if (!res.ok || (data && data.ok === false)) {
    const err = (data && data.error) || {};
    throw new ApiError(err.code || `E_HTTP_${res.status}`, err.message || `请求失败（HTTP ${res.status}）`, res.status,
      (data && data.retryAfterSeconds) || 0);
  }
  if (data === null) throw new ApiError('E_BAD_RESPONSE', '服务端返回了无法解析的响应', res.status);
  return data;
}

export const getStatus = () => apiFetch('/api/status', { notifyUnauthorized: false });
export const initAdmin = (initCode, password) => apiFetch('/api/init', { method: 'POST', body: { initCode, password }, notifyUnauthorized: false });
export const login = (password) => apiFetch('/api/login', { method: 'POST', body: { password }, notifyUnauthorized: false });
export const logout = () => apiFetch('/api/logout', { method: 'POST' });
export const getMe = () => apiFetch('/api/me', { notifyUnauthorized: false });
export const getInfo = () => apiFetch('/api/info');
export const getDevices = () => apiFetch('/api/devices');
export const getDevice = (id) => apiFetch(`/api/devices/${encodeURIComponent(id)}`);
export const getTransfers = (id) => apiFetch(`/api/devices/${encodeURIComponent(id)}/transfers`);
export const getSettings = () => apiFetch('/api/settings');
export const changePassword = (oldPassword, newPassword) => apiFetch('/api/settings/password', { method: 'POST', body: { oldPassword, newPassword } });
export const setSessionTTL = (days) => apiFetch('/api/settings/session-ttl', { method: 'POST', body: { days } });
export const regenerateToken = () => apiFetch('/api/settings/device-token/regenerate', { method: 'POST' });

export function getLogs({ limit = 200, deviceId = '', action = '' } = {}) {
  const q = new URLSearchParams();
  q.set('limit', String(limit));
  if (deviceId) q.set('deviceId', deviceId);
  if (action) q.set('action', action);
  return apiFetch(`/api/logs?${q.toString()}`);
}

export function downloadUrl(deviceId, path, offset = 0) {
  const q = new URLSearchParams();
  q.set('path', path);
  if (offset) q.set('offset', String(offset));
  return `/api/devices/${encodeURIComponent(deviceId)}/files/download?${q.toString()}`;
}

export function uploadUrl(deviceId, path, { offset = 0, overwrite = true, sha256 = '' } = {}) {
  const q = new URLSearchParams();
  q.set('path', path);
  if (offset) q.set('offset', String(offset));
  if (overwrite === false) q.set('overwrite', 'false');
  if (sha256) q.set('sha256', sha256);
  return `/api/devices/${encodeURIComponent(deviceId)}/files/upload?${q.toString()}`;
}

export function installUrl(deviceId, fileName) {
  const q = new URLSearchParams();
  q.set('fileName', fileName || 'app.apk');
  return `/api/devices/${encodeURIComponent(deviceId)}/apps/install?${q.toString()}`;
}