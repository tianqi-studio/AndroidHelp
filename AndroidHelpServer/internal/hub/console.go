package hub

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	"github.com/gorilla/websocket"

	"androidhelp-server/internal/proto"
	"androidhelp-server/internal/store"
)

var consoleUpgrader = websocket.Upgrader{
	ReadBufferSize:   8 << 10,
	WriteBufferSize:  32 << 10,
	HandshakeTimeout: 10 * time.Second,
}

// consoleRequestTimeouts 是控制台允许转发的设备请求类型及默认超时（白名单）。
var consoleRequestTimeouts = map[string]time.Duration{
	proto.MsgTerminalOpen:    25 * time.Second,
	proto.MsgTerminalResize:  10 * time.Second,
	proto.MsgTerminalClose:   20 * time.Second,
	proto.MsgScreenStart:     30 * time.Second,
	proto.MsgScreenStop:      25 * time.Second,
	proto.MsgScreenKeyframe:  10 * time.Second,
	proto.MsgInputTouch:      8 * time.Second,
	proto.MsgInputTap:        15 * time.Second,
	proto.MsgInputSwipe:      20 * time.Second,
	proto.MsgInputText:       15 * time.Second,
	proto.MsgInputKey:        15 * time.Second,
	proto.MsgFileList:        30 * time.Second,
	proto.MsgFileStat:        20 * time.Second,
	proto.MsgFileMkdir:       25 * time.Second,
	proto.MsgFileRename:      25 * time.Second,
	proto.MsgFileDelete:      90 * time.Second,
	proto.MsgAppList:         40 * time.Second,
	proto.MsgAppLaunch:       30 * time.Second,
	proto.MsgAppForceStop:    20 * time.Second,
	proto.MsgAppUninstall:    30 * time.Second,
	proto.MsgAppSetEnabled:   20 * time.Second,
	proto.MsgDeviceInfoGet:   15 * time.Second,
	proto.MsgDeviceStatusGet: 20 * time.Second,
}

// Console 一个浏览器控制台 WebSocket 连接。
type Console struct {
	hub       *Hub
	ws        *websocket.Conn
	sessionID string
	out       chan outMsg
	done      chan struct{}
	closeOnce sync.Once
	ctx       context.Context
	cancel    context.CancelFunc

	// watchDevice 受 hub.mu 保护
	watchDevice string
}

func sameHost(a, b string) bool {
	if strings.EqualFold(a, b) {
		return true
	}
	ha, hb := a, b
	if h, _, err := net.SplitHostPort(a); err == nil {
		ha = h
	}
	if h, _, err := net.SplitHostPort(b); err == nil {
		hb = h
	}
	return ha != "" && strings.EqualFold(ha, hb)
}

// checkOrigin 校验控制台 WebSocket 的 Origin 与 Host 一致（防止跨站 WebSocket 劫持）。
func (h *Hub) checkOrigin(r *http.Request) bool {
	origin := r.Header.Get("Origin")
	if origin == "" {
		return true // 非浏览器客户端（如脚本）；仍受会话 cookie 校验保护
	}
	u, err := url.Parse(origin)
	if err != nil || u.Host == "" {
		return false
	}
	if sameHost(u.Host, r.Host) {
		return true
	}
	if h.cfg.TrustProxy {
		if xfh := r.Header.Get("X-Forwarded-Host"); xfh != "" {
			first := strings.TrimSpace(strings.Split(xfh, ",")[0])
			if first != "" && sameHost(u.Host, first) {
				return true
			}
		}
	}
	return false
}

const maxConsoleConnections = 64

// ServeConsoleWS 处理控制台 WebSocket 升级（/api/console/ws），调用前必须已校验会话。
func (h *Hub) ServeConsoleWS(w http.ResponseWriter, r *http.Request, sess *store.Session) {
	h.mu.Lock()
	tooMany := len(h.consoles) >= maxConsoleConnections
	h.mu.Unlock()
	if tooMany {
		http.Error(w, "too many console connections", http.StatusServiceUnavailable)
		return
	}
	up := consoleUpgrader
	up.CheckOrigin = h.checkOrigin
	ws, err := up.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	ctx, cancel := context.WithCancel(context.Background())
	c := &Console{
		hub: h, ws: ws, sessionID: sess.ID,
		out: make(chan outMsg, 512), done: make(chan struct{}),
		ctx: ctx, cancel: cancel,
	}
	h.mu.Lock()
	if h.closed {
		h.mu.Unlock()
		cancel()
		_ = ws.Close()
		return
	}
	h.consoles[c] = struct{}{}
	h.mu.Unlock()

	go c.writeLoop()
	c.sendEvent(map[string]any{"event": "hello", "serverVersion": h.version, "protocolVersion": proto.ProtocolVersion})
	c.sendEvent(map[string]any{"event": "devices", "devices": h.ListDevices()})

	c.readLoop()

	// 清理
	h.mu.Lock()
	delete(h.consoles, c)
	c.watchDevice = ""
	for _, d := range h.devices {
		delete(d.screenSubs, c)
	}
	h.mu.Unlock()
	c.close()
}

func (c *Console) close() {
	c.closeOnce.Do(func() {
		c.cancel()
		close(c.done)
		_ = c.ws.Close()
	})
}

func (c *Console) writeLoop() {
	for {
		select {
		case <-c.done:
			return
		case msg := <-c.out:
			_ = c.ws.SetWriteDeadline(time.Now().Add(15 * time.Second))
			if err := c.ws.WriteMessage(msg.mt, msg.data); err != nil {
				c.close()
				return
			}
		}
	}
}

// sendText 发送 JSON 文本事件；队列满时最多等待 timeout，仍失败则断开该控制台（避免拖慢设备读循环）。
func (c *Console) sendText(b []byte, timeout time.Duration) bool {
	msg := outMsg{mt: websocket.TextMessage, data: b}
	select {
	case <-c.done:
		return false
	case c.out <- msg:
		return true
	default:
	}
	if timeout <= 0 {
		return false
	}
	tm := time.NewTimer(timeout)
	defer tm.Stop()
	select {
	case <-c.done:
		return false
	case c.out <- msg:
		return true
	case <-tm.C:
		log.Printf("[console] 控制台连接过慢（发送队列已满），断开")
		c.close()
		return false
	}
}

// sendScreenBinary 非阻塞发送投屏二进制包；队列满则丢弃该帧（慢消费者不拖累其他人）。
func (c *Console) sendScreenBinary(b []byte) {
	select {
	case <-c.done:
	case c.out <- outMsg{mt: websocket.BinaryMessage, data: b}:
	default:
	}
}

func (c *Console) sendEvent(v any) {
	b, err := json.Marshal(v)
	if err != nil {
		return
	}
	c.sendText(b, 3*time.Second)
}

// consoleIn 浏览器发来的控制消息。
type consoleIn struct {
	Op        string          `json:"op"`
	Rid       string          `json:"rid"`
	DeviceID  string          `json:"deviceId"`
	Type      string          `json:"type"`
	Payload   json.RawMessage `json:"payload"`
	TimeoutMs int             `json:"timeoutMs"`
	SessionID int             `json:"sessionId"`
	Data      string          `json:"data"`
}

func (c *Console) readLoop() {
	c.ws.SetReadLimit(64 * 1024)
	for {
		_ = c.ws.SetReadDeadline(time.Now().Add(300 * time.Second))
		mt, data, err := c.ws.ReadMessage()
		if err != nil {
			return
		}
		if mt != websocket.TextMessage {
			continue
		}
		var m consoleIn
		if err := json.Unmarshal(data, &m); err != nil {
			continue
		}
		switch m.Op {
		case "ping":
			c.sendEvent(map[string]any{"event": "pong", "ts": time.Now().UnixMilli()})
		case "req":
			go c.handleRequest(m)
		case "term.input":
			c.handleTermInput(m)
		case "watch":
			c.handleWatch(m.DeviceID)
		case "unwatch":
			c.hub.mu.Lock()
			c.watchDevice = ""
			c.hub.mu.Unlock()
		case "screen.subscribe":
			c.handleScreenSubscribe(m.DeviceID)
		case "screen.unsubscribe":
			c.handleScreenUnsubscribe(m.DeviceID)
		default:
			if m.Rid != "" {
				c.sendEvent(map[string]any{"event": "resp", "rid": m.Rid, "ok": false,
					"error": &proto.ErrorInfo{Code: proto.ErrBadRequest, Message: "未知操作: " + m.Op}})
			}
		}
	}
}

func (c *Console) reply(rid string, ok bool, payload any, errInfo *proto.ErrorInfo) {
	ev := map[string]any{"event": "resp", "rid": rid, "ok": ok}
	if ok {
		if payload != nil {
			ev["payload"] = payload
		}
	} else {
		if errInfo == nil {
			errInfo = &proto.ErrorInfo{Code: proto.ErrInternal, Message: "未知错误"}
		}
		ev["error"] = errInfo
	}
	c.sendEvent(ev)
}

func (c *Console) handleRequest(m consoleIn) {
	h := c.hub
	timeout, allowed := consoleRequestTimeouts[m.Type]
	if !allowed {
		c.reply(m.Rid, false, nil, &proto.ErrorInfo{Code: proto.ErrUnknownType, Message: "不支持的操作类型: " + m.Type})
		return
	}
	if m.DeviceID == "" {
		c.reply(m.Rid, false, nil, &proto.ErrorInfo{Code: proto.ErrBadRequest, Message: "缺少 deviceId"})
		return
	}
	h.mu.Lock()
	d, exists := h.devices[m.DeviceID]
	var conn *deviceConn
	if exists {
		conn = d.conn
	}
	h.mu.Unlock()
	if !exists {
		c.reply(m.Rid, false, nil, &proto.ErrorInfo{Code: proto.ErrNotFound, Message: "设备不存在"})
		return
	}
	if conn == nil {
		c.reply(m.Rid, false, nil, &proto.ErrorInfo{Code: proto.ErrDeviceOffline, Message: "设备已离线"})
		return
	}
	if m.TimeoutMs > 0 {
		t := time.Duration(m.TimeoutMs) * time.Millisecond
		if t < time.Second {
			t = time.Second
		}
		if t > 300*time.Second {
			t = 300 * time.Second
		}
		timeout = t
	}
	var payload any
	if len(m.Payload) > 0 && string(m.Payload) != "null" {
		payload = m.Payload
	}
	var hook func(*proto.Envelope)
	switch m.Type {
	case proto.MsgTerminalOpen:
		hook = func(env *proto.Envelope) { h.onTerminalOpenedHook(d, env) }
	case proto.MsgScreenStart:
		hook = func(env *proto.Envelope) { h.onScreenStartedHook(d, env) }
	}

	env, err := conn.Request(c.ctx, m.Type, payload, timeout, hook)
	if err != nil {
		if c.ctx.Err() != nil {
			return // 控制台已断开
		}
		code, msg := proto.ErrTimeout, "设备响应超时"
		if errors.Is(err, errDeviceOffline) {
			code, msg = proto.ErrDeviceOffline, "设备已离线"
		}
		c.reply(m.Rid, false, nil, &proto.ErrorInfo{Code: code, Message: msg})
		h.logConsoleRequest(m.DeviceID, m.Type, m.Payload, nil, msg)
		return
	}
	if env.IsOK() {
		var p any
		if len(env.Payload) > 0 && string(env.Payload) != "null" {
			p = env.Payload
		}
		c.reply(m.Rid, true, p, nil)
		h.logConsoleRequest(m.DeviceID, m.Type, m.Payload, env, "")
	} else {
		c.reply(m.Rid, false, nil, env.Error)
		msg := ""
		if env.Error != nil {
			msg = env.Error.Message
		}
		h.logConsoleRequest(m.DeviceID, m.Type, m.Payload, env, msg)
	}
}

// logConsoleRequest 对关键操作记录操作日志（不记录输入类高频操作）。
func (h *Hub) logConsoleRequest(deviceID, typ string, payload json.RawMessage, env *proto.Envelope, errMsg string) {
	var fields map[string]any
	if len(payload) > 0 {
		_ = json.Unmarshal(payload, &fields)
	}
	getStr := func(k string) string {
		if fields == nil {
			return ""
		}
		if v, ok := fields[k]; ok {
			if s, ok := v.(string); ok {
				return s
			}
			return fmt.Sprint(v)
		}
		return ""
	}
	ok := env != nil && env.IsOK()
	if !ok && errMsg == "" && env != nil && env.Error != nil {
		errMsg = env.Error.Message
	}
	result := "成功"
	if !ok {
		result = "失败"
	}
	withErr := func(detail string) string {
		if !ok && errMsg != "" {
			return detail + "：" + errMsg
		}
		return detail
	}
	switch typ {
	case proto.MsgTerminalOpen:
		if ok {
			var res proto.TerminalOpenedPayload
			_ = json.Unmarshal(env.Payload, &res)
			h.LogOpForDevice("terminal.open", deviceID, result,
				fmt.Sprintf("sessionId=%d shell=%s %dx%d 权限=%s", res.SessionID, res.Shell, res.Cols, res.Rows, res.PrivilegeMode))
		} else {
			h.LogOpForDevice("terminal.open", deviceID, result, withErr("打开终端"))
		}
	case proto.MsgTerminalClose:
		h.LogOpForDevice("terminal.close", deviceID, result, withErr(fmt.Sprintf("sessionId=%s", getStr("sessionId"))))
	case proto.MsgScreenStart:
		if ok {
			var res proto.ScreenStartedPayload
			_ = json.Unmarshal(env.Payload, &res)
			h.LogOpForDevice("screen.start", deviceID, result,
				fmt.Sprintf("streamId=%d %dx%d %dfps %dbps rotation=%d", res.StreamID, res.Width, res.Height, res.FrameRate, res.BitRate, res.Rotation))
		} else {
			h.LogOpForDevice("screen.start", deviceID, result, withErr("开始投屏"))
		}
	// screen.stop 的日志由设备 screen.stopped 事件统一记录（覆盖 requested/user/error/断线等原因）
	case proto.MsgAppLaunch, proto.MsgAppUninstall, proto.MsgAppForceStop, proto.MsgAppSetEnabled:
		detail := getStr("packageName")
		if typ == proto.MsgAppLaunch && getStr("activity") != "" {
			detail += " activity=" + getStr("activity")
		}
		if typ == proto.MsgAppSetEnabled {
			detail += " enabled=" + getStr("enabled")
		}
		if ok {
			var res proto.AppOpResult
			_ = json.Unmarshal(env.Payload, &res)
			if !res.Success {
				result = "失败"
				if res.Message != nil && *res.Message != "" {
					errMsg = *res.Message
				} else {
					errMsg = res.Output
				}
			}
		}
		h.LogOpForDevice(typ, deviceID, result, withErr(detail))
	case proto.MsgFileMkdir:
		h.LogOpForDevice("file.mkdir", deviceID, result, withErr(getStr("path")))
	case proto.MsgFileRename:
		h.LogOpForDevice("file.rename", deviceID, result, withErr(getStr("src")+" → "+getStr("dst")))
	case proto.MsgFileDelete:
		h.LogOpForDevice("file.delete", deviceID, result, withErr(getStr("path")))
	case proto.MsgInputKey:
		key := getStr("key")
		if key == "sleep" || key == "wakeup" || key == "power" {
			h.LogOpForDevice("input.key", deviceID, result, withErr("key="+key))
		}
	}
}

func (c *Console) handleTermInput(m consoleIn) {
	data, err := base64.StdEncoding.DecodeString(m.Data)
	if err != nil || len(data) == 0 || m.SessionID <= 0 {
		return
	}
	if len(data) > proto.MaxBinaryPayload {
		data = data[:proto.MaxBinaryPayload]
	}
	h := c.hub
	h.mu.Lock()
	d, ok := h.devices[m.DeviceID]
	var conn *deviceConn
	if ok {
		conn = d.conn
	}
	h.mu.Unlock()
	if conn == nil {
		return
	}
	frame := proto.Frame{Type: proto.FrameTerminalInput, ChannelID: uint32(m.SessionID), Payload: data}.Encode()
	_ = conn.SendBinary(c.ctx, frame, 5*time.Second)
}

func (c *Console) handleWatch(deviceID string) {
	h := c.hub
	h.mu.Lock()
	c.watchDevice = deviceID
	d, ok := h.devices[deviceID]
	var summary *DeviceSummary
	var state ScreenStateView
	var status json.RawMessage
	var statusAt int64
	var transfers []TransferView
	if ok {
		s := h.summaryLocked(d)
		summary = &s
		state = s.ScreenState
		status = s.Status
		statusAt = s.StatusAt
		transfers = s.Transfers
	}
	h.mu.Unlock()
	if !ok {
		c.sendEvent(map[string]any{"event": "watch", "deviceId": deviceID, "notFound": true})
		return
	}
	c.sendEvent(map[string]any{
		"event": "watch", "deviceId": deviceID, "device": summary, "screenState": state,
		"status": status, "statusAt": statusAt, "transfers": transfers,
	})
}

func (c *Console) handleScreenSubscribe(deviceID string) {
	h := c.hub
	var (
		needKeyframe bool
		conn         *deviceConn
		streamID     int
		cfg          []byte
		kfFlags      byte
		kfPts        int64
		kfAU         []byte
		state        ScreenStateView
		ok           bool
	)
	h.mu.Lock()
	if d, exists := h.devices[deviceID]; exists {
		ok = true
		d.screenSubs[c] = struct{}{}
		state = screenViewLocked(d)
		if s := d.screen; s != nil && s.Running {
			streamID = s.StreamID
			cfg = append([]byte(nil), s.ConfigBytes...)
			kfFlags = s.KeyframeFlags
			kfPts = s.KeyframePtsUs
			kfAU = append([]byte(nil), s.KeyframeAU...)
			if time.Since(s.LastKeyframeRequest) > time.Second {
				needKeyframe = true
				s.LastKeyframeRequest = time.Now()
			}
			conn = d.conn
		}
	}
	h.mu.Unlock()
	if !ok {
		c.sendEvent(map[string]any{"event": "screen.state", "deviceId": deviceID,
			"state": ScreenStateView{Running: false, Subscribers: 0}, "notFound": true})
		return
	}
	c.sendEvent(map[string]any{"event": "screen.state", "deviceId": deviceID, "state": state})
	if streamID == 0 {
		return
	}
	if len(cfg) > 0 {
		c.sendScreenBinary(encodeConsoleConfigPacket(streamID, cfg))
	}
	if len(kfAU) > 0 {
		c.sendScreenBinary(encodeConsoleFramePacket(streamID, kfFlags, kfPts, kfAU))
	}
	if needKeyframe && conn != nil {
		sid := streamID
		go func() {
			ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
			defer cancel()
			_, _ = conn.Request(ctx, proto.MsgScreenKeyframe, proto.ScreenRefPayload{StreamID: &sid}, 8*time.Second, nil)
		}()
	}
}

func (c *Console) handleScreenUnsubscribe(deviceID string) {
	h := c.hub
	h.mu.Lock()
	var state ScreenStateView
	ok := false
	if d, exists := h.devices[deviceID]; exists {
		delete(d.screenSubs, c)
		state = screenViewLocked(d)
		ok = true
	}
	h.mu.Unlock()
	if ok {
		c.sendEvent(map[string]any{"event": "screen.state", "deviceId": deviceID, "state": state})
	}
}
