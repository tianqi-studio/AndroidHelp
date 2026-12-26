// ws.js —— 控制台 WebSocket 客户端：请求/响应配对、事件分发、断线自动重连

import { bytesToB64, b64ToBytes } from './ui.js';

export class WsError extends Error {
  constructor(code, message) {
    super(message || code || '控制台连接失败');
    this.code = code || 'E_WS';
  }
}

export class ConsoleWS {
  constructor() {
    this.ws = null;
    this.handlers = new Map(); // event -> Set<fn>
    this.pending = new Map();  // rid -> {resolve, reject, timer}
    this.ridSeq = 0;
    this.retry = 0;
    this.reconnectTimer = null;
    this.pingTimer = null;
    this.closedByUser = false;
    this.openFlag = false;
  }

  on(event, fn) {
    if (!this.handlers.has(event)) this.handlers.set(event, new Set());
    this.handlers.get(event).add(fn);
    return () => this.off(event, fn);
  }

  off(event, fn) {
    const set = this.handlers.get(event);
    if (set) set.delete(fn);
  }

  emit(event, detail) {
    const set = this.handlers.get(event);
    if (!set) return;
    for (const fn of Array.from(set)) {
      try { fn(detail); } catch (e) { console.error('[ws] handler error', event, e); }
    }
  }

  isOpen() { return this.openFlag; }

  connect() {
    this.closedByUser = false;
    this.openSocket();
  }

  openSocket() {
    if (this.closedByUser) return;
    const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
    const url = `${proto}//${location.host}/api/console/ws`;
    let ws;
    try {
      ws = new WebSocket(url);
    } catch (e) {
      this.scheduleReconnect();
      return;
    }
    ws.binaryType = 'arraybuffer';
    this.ws = ws;

    ws.onopen = () => {
      if (this.ws !== ws) return;
      this.openFlag = true;
      this.retry = 0;
      this.startPing();
      this.emit('open', {});
    };
    ws.onmessage = (ev) => {
      if (this.ws !== ws) return;
      if (ev.data instanceof ArrayBuffer) {
        this.emit('screen.binary', ev.data);
        return;
      }
      if (typeof ev.data !== 'string') return;
      let msg;
      try { msg = JSON.parse(ev.data); } catch (e) { return; }
      if (!msg || typeof msg !== 'object') return;
      if (msg.event === 'resp') {
        const p = this.pending.get(msg.rid);
        if (!p) return;
        this.pending.delete(msg.rid);
        clearTimeout(p.timer);
        if (msg.ok) p.resolve(msg.payload === undefined ? null : msg.payload);
        else {
          const err = msg.error || {};
          p.reject(new WsError(err.code || 'E_UNKNOWN', err.message || '设备操作失败'));
        }
        return;
      }
      this.emit(msg.event, msg);
    };
    ws.onclose = () => {
      if (this.ws !== ws) return;
      this.handleDisconnect();
    };
    ws.onerror = () => { /* onclose 会随后触发 */ };
  }

  handleDisconnect() {
    const wasOpen = this.openFlag;
    this.openFlag = false;
    this.ws = null;
    this.stopPing();
    for (const [, p] of this.pending) {
      clearTimeout(p.timer);
      p.reject(new WsError('E_WS_CLOSED', '控制台连接已断开，操作未完成'));
    }
    this.pending.clear();
    if (wasOpen) this.emit('close', {});
    if (this.closedByUser) return;
    this.scheduleReconnect();
  }

  scheduleReconnect() {
    if (this.closedByUser || this.reconnectTimer) return;
    const delay = Math.min(1000 * Math.pow(2, this.retry), 10000);
    this.retry = Math.min(this.retry + 1, 6);
    this.reconnectTimer = setTimeout(() => {
      this.reconnectTimer = null;
      this.openSocket();
    }, delay);
  }

  startPing() {
    this.stopPing();
    this.pingTimer = setInterval(() => {
      this.sendRaw({ op: 'ping' });
    }, 25000);
  }

  stopPing() {
    if (this.pingTimer) { clearInterval(this.pingTimer); this.pingTimer = null; }
  }

  close() {
    this.closedByUser = true;
    if (this.reconnectTimer) { clearTimeout(this.reconnectTimer); this.reconnectTimer = null; }
    this.stopPing();
    const ws = this.ws;
    this.ws = null;
    this.openFlag = false;
    for (const [, p] of this.pending) {
      clearTimeout(p.timer);
      p.reject(new WsError('E_WS_CLOSED', '控制台连接已关闭'));
    }
    this.pending.clear();
    if (ws) { try { ws.close(); } catch (e) { /* ignore */ } }
  }

  sendRaw(obj) {
    if (!this.openFlag || !this.ws) return false;
    try { this.ws.send(JSON.stringify(obj)); return true; } catch (e) { return false; }
  }

  /** 向设备发送请求并等待响应（type 为 PROTOCOL.md 中的 S→C 请求类型）。 */
  req(deviceId, type, payload = {}, { timeoutMs = 0 } = {}) {
    if (!this.openFlag) return Promise.reject(new WsError('E_WS_CLOSED', '控制台连接已断开，请稍后重试'));
    const rid = `c-${++this.ridSeq}`;
    return new Promise((resolve, reject) => {
      const waitMs = (timeoutMs > 0 ? timeoutMs : 60000) + 8000;
      const timer = setTimeout(() => {
        if (this.pending.has(rid)) {
          this.pending.delete(rid);
          reject(new WsError('E_TIMEOUT', '等待设备响应超时'));
        }
      }, waitMs);
      this.pending.set(rid, { resolve, reject, timer });
      const msg = { op: 'req', rid, deviceId, type };
      if (payload !== undefined && payload !== null) msg.payload = payload;
      if (timeoutMs > 0) msg.timeoutMs = timeoutMs;
      if (!this.sendRaw(msg)) {
        this.pending.delete(rid);
        clearTimeout(timer);
        reject(new WsError('E_WS_CLOSED', '控制台连接已断开，请稍后重试'));
      }
    });
  }

  /** 终端键盘输入（原始字节，经 base64 包装为 JSON 二进制帧 0x10）。 */
  termInput(deviceId, sessionId, bytes) {
    if (!this.openFlag) return false;
    return this.sendRaw({ op: 'term.input', deviceId, sessionId, data: bytesToB64(bytes) });
  }

  termInputB64(deviceId, sessionId, b64) {
    if (!this.openFlag) return false;
    return this.sendRaw({ op: 'term.input', deviceId, sessionId, data: b64 });
  }

  watch(deviceId) { this.sendRaw({ op: 'watch', deviceId }); }
  unwatch() { this.sendRaw({ op: 'unwatch' }); }
  screenSubscribe(deviceId) { this.sendRaw({ op: 'screen.subscribe', deviceId }); }
  screenUnsubscribe(deviceId) { this.sendRaw({ op: 'screen.unsubscribe', deviceId }); }
}

export { b64ToBytes };