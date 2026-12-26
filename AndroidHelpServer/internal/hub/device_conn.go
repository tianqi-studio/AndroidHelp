package hub

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"log"
	"net"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/gorilla/websocket"

	"androidhelp-server/internal/proto"
	"androidhelp-server/internal/store"
)

const (
	writeWait       = 20 * time.Second
	pongWait        = 60 * time.Second
	pingPeriod      = 15 * time.Second
	helloWait       = 15 * time.Second
	maxOutQueue     = 256
	deviceUserAgent = "AndroidHelpServer"
)

var (
	errDeviceOffline  = errors.New("device offline")
	errRequestTimeout = errors.New("request timeout")
)

var deviceUpgrader = websocket.Upgrader{
	ReadBufferSize:   32 << 10,
	WriteBufferSize:  32 << 10,
	HandshakeTimeout: 10 * time.Second,
	CheckOrigin:      func(r *http.Request) bool { return true },
}

type outMsg struct {
	mt   int
	data []byte
}

type pendingReq struct {
	typ  string
	ch   chan *proto.Envelope
	done chan struct{}
	once sync.Once
	hook func(env *proto.Envelope)
}

func (p *pendingReq) stop() { p.once.Do(func() { close(p.done) }) }

// deviceConn 一条设备 WebSocket 连接。
type deviceConn struct {
	hub        *Hub
	ws         *websocket.Conn
	deviceID   string
	sessionID  string
	remoteAddr string

	out       chan outMsg
	done      chan struct{}
	closeOnce sync.Once
	reason    string

	mu        sync.Mutex
	pending   map[string]*pendingReq
	helloDone bool
	closed    bool
}

// ClientIP 返回请求来源 IP；仅在信任反向代理开关打开时读取 X-Forwarded-For。
func (h *Hub) ClientIP(r *http.Request) string {
	if h.cfg.TrustProxy {
		if xff := r.Header.Get("X-Forwarded-For"); xff != "" {
			first := strings.TrimSpace(strings.Split(xff, ",")[0])
			if first != "" {
				return first
			}
		}
	}
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err == nil && host != "" {
		return host
	}
	return r.RemoteAddr
}

// HandleDeviceWS 处理设备 WebSocket 升级（根路径 /，兼容别名 /ws）。鉴权已在调用前通过 Header 校验。
func (h *Hub) HandleDeviceWS(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	ws, err := deviceUpgrader.Upgrade(w, r, nil)
	if err != nil {
		// Upgrade 已写入错误响应
		return
	}
	c := &deviceConn{
		hub:        h,
		ws:         ws,
		remoteAddr: h.ClientIP(r),
		out:        make(chan outMsg, maxOutQueue),
		done:       make(chan struct{}),
		pending:    map[string]*pendingReq{},
	}
	go c.writeLoop()
	c.readLoop()
}

func (c *deviceConn) close(reason string) {
	c.closeOnce.Do(func() {
		c.reason = reason
		c.mu.Lock()
		c.closed = true
		for id, p := range c.pending {
			p.stop()
			delete(c.pending, id)
		}
		c.mu.Unlock()
		close(c.done)
		_ = c.ws.Close()
	})
}

func (c *deviceConn) writeLoop() {
	ticker := time.NewTicker(pingPeriod)
	defer ticker.Stop()
	for {
		select {
		case <-c.done:
			return
		case msg := <-c.out:
			_ = c.ws.SetWriteDeadline(time.Now().Add(writeWait))
			if err := c.ws.WriteMessage(msg.mt, msg.data); err != nil {
				c.close("write_error")
				return
			}
		case <-ticker.C:
			_ = c.ws.SetWriteDeadline(time.Now().Add(writeWait))
			if err := c.ws.WriteMessage(websocket.PingMessage, nil); err != nil {
				c.close("ping_error")
				return
			}
		}
	}
}

// send 把消息放入写队列；done 关闭或超时返回错误。
func (c *deviceConn) send(msg outMsg, timeout time.Duration) error {
	if timeout <= 0 {
		timeout = 5 * time.Second
	}
	t := time.NewTimer(timeout)
	defer t.Stop()
	select {
	case <-c.done:
		return errDeviceOffline
	case c.out <- msg:
		return nil
	case <-t.C:
		return errRequestTimeout
	}
}

func (c *deviceConn) sendTextWait(b []byte, timeout time.Duration) error {
	return c.send(outMsg{mt: websocket.TextMessage, data: b}, timeout)
}

// SendBinary 发送二进制帧（阻塞直到进入写队列、超时或连接关闭）。
func (c *deviceConn) SendBinary(ctx context.Context, data []byte, timeout time.Duration) error {
	if timeout <= 0 {
		timeout = 10 * time.Second
	}
	t := time.NewTimer(timeout)
	defer t.Stop()
	select {
	case <-c.done:
		return errDeviceOffline
	case <-ctx.Done():
		return ctx.Err()
	case <-t.C:
		return errRequestTimeout
	case c.out <- outMsg{mt: websocket.BinaryMessage, data: data}:
		return nil
	}
}

func (c *deviceConn) removePending(id string) {
	c.mu.Lock()
	delete(c.pending, id)
	c.mu.Unlock()
}

// Request 向设备发送请求并等待响应（按 reqId 配对）。hook 在设备读循环内、响应成功时同步执行。
func (c *deviceConn) Request(ctx context.Context, typ string, payload any, timeout time.Duration, hook func(env *proto.Envelope)) (*proto.Envelope, error) {
	if timeout <= 0 {
		timeout = 20 * time.Second
	}
	id := proto.NewID()
	p := &pendingReq{typ: typ, ch: make(chan *proto.Envelope, 1), done: make(chan struct{}), hook: hook}
	c.mu.Lock()
	if c.closed {
		c.mu.Unlock()
		return nil, errDeviceOffline
	}
	c.pending[id] = p
	c.mu.Unlock()

	env := proto.NewRequest(id, typ, payload)
	b, err := json.Marshal(env)
	if err != nil {
		c.removePending(id)
		return nil, err
	}
	if err := c.sendTextWait(b, 5*time.Second); err != nil {
		c.removePending(id)
		return nil, errDeviceOffline
	}
	timer := time.NewTimer(timeout)
	defer timer.Stop()
	select {
	case resp := <-p.ch:
		return resp, nil
	case <-p.done:
		return nil, errDeviceOffline
	case <-timer.C:
		c.removePending(id)
		return nil, errRequestTimeout
	case <-ctx.Done():
		c.removePending(id)
		return nil, ctx.Err()
	}
}

func (c *deviceConn) readLoop() {
	defer func() {
		c.close("read_exit")
		c.hub.handleDeviceDisconnect(c)
	}()
	_ = c.ws.SetReadDeadline(time.Now().Add(helloWait))
	for {
		mt, data, err := c.ws.ReadMessage()
		if err != nil {
			if c.helloDone {
				c.reason = "connection_lost"
			}
			return
		}
		now := time.Now()
		_ = c.ws.SetReadDeadline(now.Add(pongWait))
		c.hub.touchDevice(c.deviceID)
		switch mt {
		case websocket.TextMessage:
			if len(data) > proto.MaxTextFrameSize {
				log.Printf("[ws] 设备 %s 文本帧过大(%d)，已丢弃", c.deviceID, len(data))
				continue
			}
			c.handleText(data)
		case websocket.BinaryMessage:
			if len(data) > proto.MaxBinaryFrameSize {
				log.Printf("[ws] 设备 %s 二进制帧过大(%d)，已丢弃", c.deviceID, len(data))
				continue
			}
			f, err := proto.DecodeFrame(data)
			if err != nil {
				log.Printf("[ws] 设备 %s 二进制帧非法(%v)，已丢弃", c.deviceID, err)
				continue
			}
			c.handleBinary(f)
		}
	}
}

func (c *deviceConn) handleText(data []byte) {
	var env proto.Envelope
	if err := json.Unmarshal(data, &env); err != nil {
		log.Printf("[ws] 设备 %s 文本帧 JSON 非法: %v", c.deviceID, err)
		return
	}
	if !c.helloDone {
		if env.Type == proto.MsgHello && env.ReqID == "" {
			c.handleHello(&env)
			return
		}
		log.Printf("[ws] 设备连接首条消息不是 hello（type=%s），断开", env.Type)
		c.close("protocol_error")
		return
	}
	if env.IsResponse() {
		c.routeResponse(&env)
		return
	}
	switch env.Type {
	case proto.MsgPing:
		c.handlePing(&env)
	case proto.MsgHello:
		// 重复 hello：再回一次 ack
		c.sendHelloAck(env.ID, env.Version, true, "", "")
	case proto.MsgDeviceInfo:
		c.handleDeviceInfo(env.Payload)
	case proto.MsgDeviceStatus:
		c.handleDeviceStatus(env.Payload)
	case proto.MsgTerminalExit:
		c.hub.handleTerminalExit(c, env.Payload)
	case proto.MsgScreenConfig:
		c.hub.handleScreenConfig(c, env.Payload)
	case proto.MsgScreenStopped:
		c.hub.handleScreenStopped(c, env.Payload)
	case proto.MsgFileTransferProg, proto.MsgFileTransferDone, proto.MsgFileTransferFailed:
		c.hub.handleTransferEvent(c, env.Type, env.Payload)
	case proto.MsgAppInstallProg:
		c.hub.handleInstallProgress(c, env.Payload)
	case proto.MsgInputError:
		c.hub.handleInputError(c, env.Payload)
	default:
		log.Printf("[ws] 设备 %s 未知消息类型 %s，已忽略", c.deviceID, env.Type)
	}
}

func (c *deviceConn) routeResponse(env *proto.Envelope) {
	c.mu.Lock()
	p, ok := c.pending[env.ReqID]
	if ok {
		delete(c.pending, env.ReqID)
	}
	c.mu.Unlock()
	if !ok {
		return
	}
	if env.IsOK() && p.hook != nil {
		p.hook(env)
	}
	select {
	case p.ch <- env:
	default:
	}
}

func (c *deviceConn) sendHelloAck(reqID string, reqVersion int, ok bool, errCode, errMsg string) {
	var env *proto.Envelope
	if ok {
		okv := true
		payload, _ := json.Marshal(proto.HelloAckPayload{
			ServerVersion:       c.hub.version,
			SessionID:           c.sessionID,
			HeartbeatIntervalMs: c.hub.cfg.HeartbeatIntervalSec * 1000,
		})
		env = &proto.Envelope{
			Version: proto.ProtocolVersion,
			ID:      proto.NewID(),
			Type:    proto.MsgHelloAck,
			ReqID:   reqID,
			TS:      time.Now().UnixMilli(),
			OK:      &okv,
			Payload: payload,
		}
	} else {
		env = proto.NewErrorResponse(reqID, proto.MsgHelloAck, errCode, errMsg, "")
	}
	b, err := json.Marshal(env)
	if err != nil {
		return
	}
	_ = c.sendTextWait(b, 5*time.Second)
}

func (c *deviceConn) handleHello(env *proto.Envelope) {
	var info proto.DeviceInfo
	if err := json.Unmarshal(env.Payload, &info); err != nil {
		c.sendHelloAck(env.ID, env.Version, false, proto.ErrBadRequest, "hello payload 解析失败")
		c.close("bad_hello")
		return
	}
	if env.Version > proto.ProtocolVersion || (info.ProtocolVersion != 0 && info.ProtocolVersion > proto.ProtocolVersion) {
		c.sendHelloAck(env.ID, env.Version, false, proto.ErrUnsupportedVersion, "协议版本不受支持，服务端仅支持 version 1")
		c.close("unsupported_version")
		return
	}
	if info.ProtocolVersion == 0 {
		info.ProtocolVersion = proto.ProtocolVersion
	}
	if strings.TrimSpace(info.DeviceName) == "" {
		if info.Model != "" {
			info.DeviceName = info.Model
		} else {
			info.DeviceName = "Android 设备"
		}
	}
	if info.PrivilegeMode == "" {
		info.PrivilegeMode = "none"
	}
	if info.Capabilities == nil {
		info.Capabilities = []string{}
	}

	deviceID := deriveDeviceID(&info)
	now := time.Now().UnixMilli()
	c.deviceID = deviceID
	c.sessionID = "sess-" + randomShortID()

	var oldConn *deviceConn
	var oldSessions []TerminalSession
	var oldScreen *proto.ScreenStoppedPayload
	var watchers []*Console

	c.hub.mu.Lock()
	d, ok := c.hub.devices[deviceID]
	if !ok {
		d = newDevice(deviceID)
		c.hub.devices[deviceID] = d
	}
	if d.conn != nil && d.conn != c {
		oldConn = d.conn
	}
	// 清理旧连接遗留的会话/投屏/进行中的任务
	for sid, ts := range d.terminals {
		oldSessions = append(oldSessions, *ts)
		delete(d.terminals, sid)
	}
	if d.screen != nil && d.screen.Running {
		oldScreen = &proto.ScreenStoppedPayload{StreamID: d.screen.StreamID, Reason: "replaced", Message: "设备重新连接"}
	}
	d.screen = nil
	for _, task := range d.downloads {
		task.fail("设备重新连接")
	}
	for _, task := range d.uploads {
		task.fail("设备重新连接")
	}
	for _, task := range d.installs {
		task.fail("设备重新连接")
	}
	d.downloads = map[int]*DownloadTask{}
	d.uploads = map[int]*UploadTask{}
	d.installs = map[int]*InstallTask{}
	for id, tv := range d.transfers {
		if tv.Status == "running" {
			tv.Status = "failed"
			tv.Error = "设备重新连接，任务中断"
			tv.UpdatedAt = now
			_ = id
		}
	}

	d.conn = c
	d.Online = true
	d.ConnectedAt = now
	d.LastOnlineAt = now
	d.LastSeenAt = now
	d.RemoteAddr = c.remoteAddr
	d.Info = info
	d.HasInfo = true
	watchers = c.hub.watchersLocked(deviceID)
	summary := c.hub.summaryLocked(d)
	c.hub.mu.Unlock()

	if oldConn != nil {
		oldConn.close("replaced")
	}
	for _, ts := range oldSessions {
		c.hub.sendEventTo(watchers, map[string]any{
			"event": "term.exit", "deviceId": deviceID, "sessionId": ts.SessionID,
			"exitCode": -1, "signal": 0, "reason": "device_reconnected",
		})
	}
	if oldScreen != nil {
		c.hub.sendEventTo(watchers, map[string]any{
			"event": "screen.stopped", "deviceId": deviceID, "streamId": oldScreen.StreamID,
			"reason": oldScreen.Reason, "message": oldScreen.Message,
		})
	}

	c.helloDone = true
	c.sendHelloAck(env.ID, env.Version, true, "", "")

	// 持久化设备信息
	infoJSON, _ := json.Marshal(info)
	_ = c.hub.st.SaveDevice(store.DeviceRecord{
		ID: deviceID, InfoJSON: string(infoJSON), RemoteAddr: c.remoteAddr,
		ConnectedAt: now, LastSeenAt: now, LastOnlineAt: now, Online: true,
	})
	c.hub.broadcastEvent("device", map[string]any{"device": summary})
	c.hub.broadcastEvent("screen.state", map[string]any{"deviceId": deviceID, "state": screenViewLocked(d)})
	c.hub.LogOpForDevice("device.connect", deviceID, "成功",
		"型号 "+info.Model+" · 权限 "+info.PrivilegeMode+" · 来源 "+c.remoteAddr)
}

func (c *deviceConn) handlePing(env *proto.Envelope) {
	var p struct {
		TS int64 `json:"ts"`
	}
	_ = json.Unmarshal(env.Payload, &p)
	if p.TS == 0 {
		p.TS = env.TS
	}
	now := time.Now().UnixMilli()
	ok := true
	payload, _ := json.Marshal(proto.PongPayload{TS: p.TS, ServerTs: now})
	resp := &proto.Envelope{
		Version: proto.ProtocolVersion,
		ID:      proto.NewID(),
		Type:    proto.MsgPong,
		TS:      now,
		ReqID:   env.ID,
		OK:      &ok,
		Payload: payload,
	}
	b, err := json.Marshal(resp)
	if err != nil {
		return
	}
	_ = c.sendTextWait(b, 5*time.Second)
}

func (c *deviceConn) handleDeviceInfo(raw json.RawMessage) {
	var info proto.DeviceInfo
	if err := json.Unmarshal(raw, &info); err != nil {
		return
	}
	if strings.TrimSpace(info.DeviceName) == "" {
		info.DeviceName = info.Model
	}
	now := time.Now().UnixMilli()
	c.hub.mu.Lock()
	d, ok := c.hub.devices[c.deviceID]
	if !ok || d.conn != c {
		c.hub.mu.Unlock()
		return
	}
	d.Info = info
	d.HasInfo = true
	summary := c.hub.summaryLocked(d)
	c.hub.mu.Unlock()
	infoJSON, _ := json.Marshal(info)
	_ = c.hub.st.SaveDevice(store.DeviceRecord{
		ID: c.deviceID, InfoJSON: string(infoJSON), RemoteAddr: d.RemoteAddr,
		ConnectedAt: d.ConnectedAt, LastSeenAt: now, LastOnlineAt: d.LastOnlineAt, Online: true,
	})
	c.hub.broadcastEvent("device", map[string]any{"device": summary})
}

func (c *deviceConn) handleDeviceStatus(raw json.RawMessage) {
	if len(raw) == 0 {
		return
	}
	now := time.Now().UnixMilli()
	cp := append(json.RawMessage(nil), raw...)
	c.hub.mu.Lock()
	d, ok := c.hub.devices[c.deviceID]
	if !ok || d.conn != c {
		c.hub.mu.Unlock()
		return
	}
	d.StatusRaw = cp
	d.StatusAt = now
	targets := c.hub.watchersLocked(c.deviceID)
	c.hub.mu.Unlock()
	c.hub.sendEventTo(targets, map[string]any{"event": "status", "deviceId": c.deviceID, "status": cp})
}

func (c *deviceConn) handleBinary(f proto.Frame) {
	c.hub.handleDeviceBinary(c, f)
}

func (c *deviceConn) handleBinaryTerminalOutput(f proto.Frame) {
	sid := int(f.ChannelID)
	c.hub.mu.Lock()
	targets := c.hub.watchersLocked(c.deviceID)
	c.hub.mu.Unlock()
	if len(targets) == 0 {
		return
	}
	ev := map[string]any{
		"event": "term.output", "deviceId": c.deviceID, "sessionId": sid,
		"data": base64.StdEncoding.EncodeToString(f.Payload),
	}
	c.hub.sendEventTo(targets, ev)
}
