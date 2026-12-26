package hub

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"log"
	"time"

	"androidhelp-server/internal/proto"
)

func randomShortID() string {
	b := make([]byte, 6)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

func (h *Hub) touchDevice(deviceID string) {
	if deviceID == "" {
		return
	}
	now := time.Now().UnixMilli()
	h.mu.Lock()
	if d, ok := h.devices[deviceID]; ok {
		d.LastSeenAt = now
	}
	h.mu.Unlock()
}

// handleDeviceDisconnect 清理离线设备的全部活跃会话并通知控制台。
func (h *Hub) handleDeviceDisconnect(c *deviceConn) {
	id := c.deviceID
	if id == "" {
		return
	}
	now := time.Now().UnixMilli()
	var (
		summary         DeviceSummary
		watchers        []*Console
		sessions        []TerminalSession
		stopped         *proto.ScreenStoppedPayload
		failedTransfers []TransferView
		deviceName      string
		ok              bool
	)

	h.mu.Lock()
	d := h.devices[id]
	if d == nil || d.conn != c {
		h.mu.Unlock()
		return
	}
	d.conn = nil
	d.Online = false
	d.LastSeenAt = now
	d.LastOnlineAt = now
	deviceName = d.Info.DeviceName
	for sid, ts := range d.terminals {
		sessions = append(sessions, *ts)
		delete(d.terminals, sid)
	}
	if d.screen != nil && d.screen.Running {
		stopped = &proto.ScreenStoppedPayload{StreamID: d.screen.StreamID, Reason: "disconnected", Message: "设备已断开连接"}
	}
	d.screen = nil

	markFailed := func(transferID int, msg string) {
		if tv, ok2 := h.updateTransferLocked(d, transferID, func(tv *TransferView) {
			if tv.Status == "running" {
				tv.Status = "failed"
				tv.Error = msg
			}
		}); ok2 {
			failedTransfers = append(failedTransfers, tv)
		}
	}
	for _, task := range d.downloads {
		if task.fail("设备已断开连接") {
			markFailed(task.TransferID, "设备已断开连接")
			task.stop()
		}
	}
	for _, task := range d.uploads {
		if task.fail("设备已断开连接") {
			markFailed(task.TransferID, "设备已断开连接")
			task.stop()
		}
	}
	for _, task := range d.installs {
		if task.fail("设备已断开连接") {
			markFailed(task.InstallID, "设备已断开连接")
			task.stop()
		}
	}
	d.downloads = map[int]*DownloadTask{}
	d.uploads = map[int]*UploadTask{}
	d.installs = map[int]*InstallTask{}

	watchers = h.watchersLocked(id)
	summary = h.summaryLocked(d)
	ok = true
	h.mu.Unlock()

	if !ok {
		return
	}

	for _, ts := range sessions {
		h.sendEventTo(watchers, map[string]any{
			"event": "term.exit", "deviceId": id, "sessionId": ts.SessionID,
			"exitCode": -1, "signal": 0, "reason": "device_disconnected",
		})
	}
	if stopped != nil {
		h.sendEventTo(watchers, map[string]any{
			"event": "screen.stopped", "deviceId": id, "streamId": stopped.StreamID,
			"reason": stopped.Reason, "message": stopped.Message,
		})
	}
	for _, tv := range failedTransfers {
		h.sendEventTo(watchers, map[string]any{"event": "transfer", "deviceId": id, "transfer": tv})
	}
	h.broadcastEvent("device.offline", map[string]any{"deviceId": id, "device": summary})
	_ = h.st.SetDeviceOffline(id, now, now)
	if deviceName == "" {
		deviceName = summary.Name
	}
	h.LogOp("device.disconnect", id, deviceName, "离线", "设备连接断开")
}

func (h *Hub) handleTerminalExit(c *deviceConn, raw json.RawMessage) {
	var p proto.TerminalExitPayload
	if err := json.Unmarshal(raw, &p); err != nil {
		return
	}
	h.mu.Lock()
	d, ok := h.devices[c.deviceID]
	if !ok || d.conn != c {
		h.mu.Unlock()
		return
	}
	delete(d.terminals, p.SessionID)
	watchers := h.watchersLocked(c.deviceID)
	h.mu.Unlock()
	h.sendEventTo(watchers, map[string]any{
		"event": "term.exit", "deviceId": c.deviceID, "sessionId": p.SessionID,
		"exitCode": p.ExitCode, "signal": p.Signal,
	})
	h.LogOpForDevice("terminal.exit", c.deviceID, "退出",
		fmt.Sprintf("sessionId=%d exitCode=%d signal=%d", p.SessionID, p.ExitCode, p.Signal))
}

func (h *Hub) handleScreenConfig(c *deviceConn, raw json.RawMessage) {
	var p proto.ScreenConfigPayload
	if err := json.Unmarshal(raw, &p); err != nil {
		return
	}
	h.mu.Lock()
	d, ok := h.devices[c.deviceID]
	if !ok || d.conn != c {
		h.mu.Unlock()
		return
	}
	if d.screen != nil && d.screen.Running && (p.StreamID == 0 || p.StreamID == d.screen.StreamID) {
		s := d.screen
		if p.Width > 0 {
			s.Width = p.Width
		}
		if p.Height > 0 {
			s.Height = p.Height
		}
		s.Rotation = p.Rotation
		if p.BitRate > 0 {
			s.BitRate = p.BitRate
		}
		if p.FrameRate > 0 {
			s.FrameRate = p.FrameRate
		}
		// 管线重建：旧 SPS/PPS 与关键帧已失效
		s.ConfigBytes = nil
		s.KeyframeAU = nil
		if p.StreamID == 0 {
			p.StreamID = s.StreamID
		}
	}
	targets := h.screenTargetsLocked(c.deviceID)
	state := screenViewLocked(d)
	h.mu.Unlock()

	ev := map[string]any{
		"event": "screen.config", "deviceId": c.deviceID, "streamId": p.StreamID,
		"width": p.Width, "height": p.Height, "rotation": p.Rotation,
		"bitRate": p.BitRate, "frameRate": p.FrameRate,
	}
	h.sendEventTo(targets, ev)
	h.sendEventTo(targets, map[string]any{"event": "screen.state", "deviceId": c.deviceID, "state": state})
	h.LogOpForDevice("screen.config", c.deviceID, "已调整",
		fmt.Sprintf("%dx%d rotation=%d bitRate=%d frameRate=%d", p.Width, p.Height, p.Rotation, p.BitRate, p.FrameRate))
}

func (h *Hub) handleScreenStopped(c *deviceConn, raw json.RawMessage) {
	var p proto.ScreenStoppedPayload
	if err := json.Unmarshal(raw, &p); err != nil {
		return
	}
	h.mu.Lock()
	d, ok := h.devices[c.deviceID]
	if !ok || d.conn != c {
		h.mu.Unlock()
		return
	}
	if d.screen != nil && (p.StreamID == 0 || p.StreamID == d.screen.StreamID) {
		if p.StreamID == 0 {
			p.StreamID = d.screen.StreamID
		}
		d.screen = nil
	}
	targets := h.screenTargetsLocked(c.deviceID)
	state := screenViewLocked(d)
	h.mu.Unlock()

	h.sendEventTo(targets, map[string]any{
		"event": "screen.stopped", "deviceId": c.deviceID, "streamId": p.StreamID,
		"reason": p.Reason, "message": p.Message,
	})
	h.sendEventTo(targets, map[string]any{"event": "screen.state", "deviceId": c.deviceID, "state": state})
	result := "已停止"
	if p.Reason == "error" {
		result = "异常结束"
	}
	detail := "reason=" + p.Reason
	if p.Message != "" {
		detail += " " + p.Message
	}
	h.LogOpForDevice("screen.stop", c.deviceID, result, detail)
}

func (h *Hub) handleInputError(c *deviceConn, raw json.RawMessage) {
	var p proto.InputErrorPayload
	if err := json.Unmarshal(raw, &p); err != nil {
		return
	}
	h.mu.Lock()
	targets := h.watchersLocked(c.deviceID)
	h.mu.Unlock()
	h.sendEventTo(targets, map[string]any{
		"event": "input.error", "deviceId": c.deviceID,
		"action": p.Action, "code": p.Code, "message": p.Message,
	})
}

func (h *Hub) handleInstallProgress(c *deviceConn, raw json.RawMessage) {
	var p proto.AppInstallProgressPayload
	if err := json.Unmarshal(raw, &p); err != nil {
		return
	}
	h.mu.Lock()
	d, ok := h.devices[c.deviceID]
	if !ok || d.conn != c {
		h.mu.Unlock()
		return
	}
	if task, exists := d.installs[p.InstallID]; exists {
		task.setReceived(p.Received)
	}
	tv, tvOK := h.updateTransferLocked(d, p.InstallID, func(tv *TransferView) {
		if p.Received > tv.Transferred {
			tv.Transferred = p.Received
		}
	})
	h.mu.Unlock()
	if tvOK {
		h.broadcastTransfer(c.deviceID, tv)
	}
}

// handleDeviceBinary 分发设备发来的二进制帧。
func (h *Hub) handleDeviceBinary(c *deviceConn, f proto.Frame) {
	switch f.Type {
	case proto.FrameTerminalOutput:
		c.handleBinaryTerminalOutput(f)
	case proto.FrameScreenCodecConfig:
		h.handleScreenCodecConfig(c, f)
	case proto.FrameScreenFrame:
		h.handleScreenFrame(c, f)
	case proto.FrameFileDownloadData:
		h.handleDownloadFrame(c, f)
	default:
		log.Printf("[ws] 设备 %s 发来未知二进制帧类型 0x%02x，已忽略", c.deviceID, f.Type)
	}
}

// onScreenStartedHook 在设备读循环内同步登记投屏会话（保证紧随其后的视频帧不丢）。
func (h *Hub) onScreenStartedHook(d *Device, env *proto.Envelope) {
	var p proto.ScreenStartedPayload
	if err := json.Unmarshal(env.Payload, &p); err != nil {
		return
	}
	now := time.Now().UnixMilli()
	h.mu.Lock()
	if d.conn == nil {
		h.mu.Unlock()
		return
	}
	d.screen = &ScreenState{
		Running: true, StreamID: p.StreamID, Width: p.Width, Height: p.Height,
		BitRate: p.BitRate, FrameRate: p.FrameRate, Rotation: p.Rotation, Codec: p.Codec,
		StartedAt: now,
	}
	targets := h.screenTargetsLocked(d.ID)
	state := screenViewLocked(d)
	h.mu.Unlock()
	h.sendEventTo(targets, map[string]any{"event": "screen.state", "deviceId": d.ID, "state": state})
}

// onTerminalOpenedHook 在设备读循环内同步登记终端会话。
func (h *Hub) onTerminalOpenedHook(d *Device, env *proto.Envelope) {
	var p proto.TerminalOpenedPayload
	if err := json.Unmarshal(env.Payload, &p); err != nil {
		return
	}
	now := time.Now().UnixMilli()
	h.mu.Lock()
	if d.conn != nil {
		d.terminals[p.SessionID] = &TerminalSession{
			SessionID: p.SessionID, Cols: p.Cols, Rows: p.Rows, Shell: p.Shell, CreatedAt: now,
		}
	}
	targets := h.watchersLocked(d.ID)
	state := h.summaryLocked(d)
	h.mu.Unlock()
	_ = targets
	_ = state
}
