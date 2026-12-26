// Package hub 实现设备连接注册表、控制台连接、请求/响应配对、路由与会话状态管理。
package hub

import (
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"sync"
	"time"

	"androidhelp-server/internal/config"
	"androidhelp-server/internal/proto"
	"androidhelp-server/internal/store"
)

// TerminalSession 终端会话记录。
type TerminalSession struct {
	SessionID int    `json:"sessionId"`
	Cols      int    `json:"cols"`
	Rows      int    `json:"rows"`
	Shell     string `json:"shell"`
	CreatedAt int64  `json:"createdAt"`
}

// ScreenState 投屏会话状态（含最新 SPS/PPS 与最近关键帧，供后订阅的控制台立即解码）。
type ScreenState struct {
	Running             bool
	StreamID            int
	Width               int
	Height              int
	BitRate             int
	FrameRate           int
	Rotation            int
	Codec               string
	ConfigBytes         []byte
	KeyframeFlags       byte
	KeyframePtsUs       int64
	KeyframeAU          []byte
	StartedAt           int64
	LastKeyframeRequest time.Time
}

// ScreenStateView 为对外 JSON 视图。
type ScreenStateView struct {
	Running     bool   `json:"running"`
	StreamID    int    `json:"streamId,omitempty"`
	Width       int    `json:"width,omitempty"`
	Height      int    `json:"height,omitempty"`
	BitRate     int    `json:"bitRate,omitempty"`
	FrameRate   int    `json:"frameRate,omitempty"`
	Rotation    int    `json:"rotation,omitempty"`
	Codec       string `json:"codec,omitempty"`
	Subscribers int    `json:"subscribers"`
}

// TransferView 文件/安装任务视图（供前端任务列表展示）。
type TransferView struct {
	ID          int    `json:"id"`
	Direction   string `json:"direction"` // download | upload | install
	Path        string `json:"path"`
	Total       int64  `json:"total"`
	Transferred int64  `json:"transferred"`
	Status      string `json:"status"` // running | completed | failed | cancelled
	Error       string `json:"error,omitempty"`
	StartedAt   int64  `json:"startedAt"`
	UpdatedAt   int64  `json:"updatedAt"`
}

// DeviceSummary 设备摘要（设备列表 / 详情）。
type DeviceSummary struct {
	ID               string            `json:"id"`
	Name             string            `json:"name"`
	Model            string            `json:"model"`
	Manufacturer     string            `json:"manufacturer"`
	Brand            string            `json:"brand"`
	AndroidVersion   string            `json:"androidVersion"`
	SDKInt           int               `json:"sdkInt"`
	AppVersion       string            `json:"appVersion"`
	AppVersionCode   int64             `json:"appVersionCode"`
	PrivilegeMode    string            `json:"privilegeMode"`
	PrivilegeSummary string            `json:"privilegeSummary"`
	Screen           proto.ScreenInfo  `json:"screen"`
	KernelVersion    string            `json:"kernelVersion"`
	Capabilities     []string          `json:"capabilities"`
	Locale           string            `json:"locale,omitempty"`
	Online           bool              `json:"online"`
	RemoteAddr       string            `json:"remoteAddr"`
	ConnectedAt      int64             `json:"connectedAt"`
	LastSeenAt       int64             `json:"lastSeenAt"`
	LastOnlineAt     int64             `json:"lastOnlineAt"`
	Terminals        []TerminalSession `json:"terminals"`
	ScreenState      ScreenStateView   `json:"screenState"`
	Status           json.RawMessage   `json:"status,omitempty"`
	StatusAt         int64             `json:"statusAt,omitempty"`
	Transfers        []TransferView    `json:"transfers"`
}

// Device 是一台被控设备的运行时状态；除 conn 自身字段外，均受 Hub.mu 保护。
type Device struct {
	ID           string
	Info         proto.DeviceInfo
	HasInfo      bool
	Online       bool
	ConnectedAt  int64
	LastSeenAt   int64
	LastOnlineAt int64
	RemoteAddr   string

	StatusRaw json.RawMessage
	StatusAt  int64

	conn          *deviceConn
	terminals     map[int]*TerminalSession
	screen        *ScreenState
	screenSubs    map[*Console]struct{}
	transfers     map[int]*TransferView
	transferOrder []int
	downloads     map[int]*DownloadTask
	uploads       map[int]*UploadTask
	installs      map[int]*InstallTask
}

// Hub 管理全部设备与控制台连接。
type Hub struct {
	mu       sync.Mutex
	st       *store.Store
	cfg      *config.Config
	version  string
	tokenOK  func(string) bool
	devices  map[string]*Device
	consoles map[*Console]struct{}
	closed   bool
}

// New 创建 Hub，并从数据库加载历史设备记录（全部先标记离线）。
func New(st *store.Store, cfg *config.Config, version string, tokenOK func(string) bool) (*Hub, error) {
	h := &Hub{
		st: st, cfg: cfg, version: version, tokenOK: tokenOK,
		devices:  map[string]*Device{},
		consoles: map[*Console]struct{}{},
	}
	_ = st.ResetAllOnline()
	recs, err := st.LoadDevices()
	if err != nil {
		return nil, err
	}
	for _, r := range recs {
		d := newDevice(r.ID)
		var info proto.DeviceInfo
		if json.Unmarshal([]byte(r.InfoJSON), &info) == nil {
			d.Info = info
			d.HasInfo = true
		}
		d.RemoteAddr = r.RemoteAddr
		d.ConnectedAt = r.ConnectedAt
		d.LastSeenAt = r.LastSeenAt
		d.LastOnlineAt = r.LastOnlineAt
		d.Online = false
		h.devices[d.ID] = d
	}
	return h, nil
}

func newDevice(id string) *Device {
	return &Device{
		ID:         id,
		terminals:  map[int]*TerminalSession{},
		screenSubs: map[*Console]struct{}{},
		transfers:  map[int]*TransferView{},
		downloads:  map[int]*DownloadTask{},
		uploads:    map[int]*UploadTask{},
		installs:   map[int]*InstallTask{},
	}
}

// Shutdown 关闭全部设备与控制台连接。
func (h *Hub) Shutdown() {
	h.mu.Lock()
	h.closed = true
	var conns []*deviceConn
	for _, d := range h.devices {
		if d.conn != nil {
			conns = append(conns, d.conn)
		}
	}
	consoles := make([]*Console, 0, len(h.consoles))
	for c := range h.consoles {
		consoles = append(consoles, c)
	}
	h.mu.Unlock()
	for _, c := range conns {
		c.close("server_shutdown")
	}
	for _, c := range consoles {
		c.close()
	}
}

// DisconnectAllDevices 断开全部在线设备（重新生成设备 Token 后调用）。
func (h *Hub) DisconnectAllDevices(reason string) int {
	h.mu.Lock()
	var conns []*deviceConn
	for _, d := range h.devices {
		if d.conn != nil {
			conns = append(conns, d.conn)
		}
	}
	h.mu.Unlock()
	for _, c := range conns {
		c.close(reason)
	}
	return len(conns)
}

// deriveDeviceID 由 hello 中的稳定设备特征派生设备 id（协议 hello 未携带 deviceId）。
func deriveDeviceID(info *proto.DeviceInfo) string {
	sum := sha256.Sum256([]byte(info.Manufacturer + "\x00" + info.Model + "\x00" + info.DeviceName + "\x00" + info.KernelVersion))
	return "dev-" + hex.EncodeToString(sum[:])[:12]
}

// ---------------------------------------------------------------------------
// 日志与广播
// ---------------------------------------------------------------------------

// LogOp 写入一条操作日志并实时推送给所有控制台。
func (h *Hub) LogOp(action, deviceID, deviceName, result, detail string) {
	e := store.OpLog{
		TS: time.Now().UnixMilli(), Action: action, DeviceID: deviceID, DeviceName: deviceName, Result: result, Detail: detail,
	}
	if id, err := h.st.AddLog(e); err == nil {
		e.ID = id
	}
	b, err := json.Marshal(map[string]any{"event": "log", "log": e})
	if err != nil {
		return
	}
	h.broadcastAllRaw(b)
}

// LogOpForDevice 自动补全设备名后记录日志。
func (h *Hub) LogOpForDevice(action, deviceID, result, detail string) {
	h.LogOp(action, deviceID, h.deviceName(deviceID), result, detail)
}

func (h *Hub) deviceName(deviceID string) string {
	h.mu.Lock()
	defer h.mu.Unlock()
	if d, ok := h.devices[deviceID]; ok && d.HasInfo {
		if d.Info.DeviceName != "" {
			return d.Info.DeviceName
		}
		return d.Info.Model
	}
	return ""
}

func (h *Hub) consoleSnapshot() []*Console {
	h.mu.Lock()
	defer h.mu.Unlock()
	out := make([]*Console, 0, len(h.consoles))
	for c := range h.consoles {
		out = append(out, c)
	}
	return out
}

// broadcastAllRaw 向所有控制台推送已序列化的 JSON 文本。
func (h *Hub) broadcastAllRaw(raw []byte) {
	for _, c := range h.consoleSnapshot() {
		c.sendText(raw, 3*time.Second)
	}
}

// broadcastAll 序列化后广播给全部控制台（设备列表变化、日志等）。
func (h *Hub) broadcastAll(v any) {
	b, err := json.Marshal(v)
	if err != nil {
		return
	}
	h.broadcastAllRaw(b)
}

func (h *Hub) broadcastEvent(event string, fields map[string]any) {
	m := map[string]any{"event": event}
	for k, v := range fields {
		m[k] = v
	}
	h.broadcastAll(m)
}

// watchersLocked 返回正在查看指定设备的控制台（调用方持有 h.mu）。
func (h *Hub) watchersLocked(deviceID string) []*Console {
	var out []*Console
	for c := range h.consoles {
		if c.watchDevice == deviceID {
			out = append(out, c)
		}
	}
	return out
}

// screenTargetsLocked 返回投屏事件的接收者：正在查看该设备的控制台 + 投屏订阅者（去重）。
func (h *Hub) screenTargetsLocked(deviceID string) []*Console {
	seen := map[*Console]bool{}
	var out []*Console
	for _, c := range h.watchersLocked(deviceID) {
		if !seen[c] {
			seen[c] = true
			out = append(out, c)
		}
	}
	if d, ok := h.devices[deviceID]; ok {
		for c := range d.screenSubs {
			if !seen[c] {
				seen[c] = true
				out = append(out, c)
			}
		}
	}
	return out
}

func (h *Hub) sendEventTo(consoles []*Console, v any) {
	if len(consoles) == 0 {
		return
	}
	b, err := json.Marshal(v)
	if err != nil {
		return
	}
	for _, c := range consoles {
		c.sendText(b, 3*time.Second)
	}
}

// ---------------------------------------------------------------------------
// 摘要视图
// ---------------------------------------------------------------------------

func screenViewLocked(d *Device) ScreenStateView {
	v := ScreenStateView{Subscribers: len(d.screenSubs)}
	if d.screen != nil && d.screen.Running {
		s := d.screen
		v.Running = true
		v.StreamID = s.StreamID
		v.Width = s.Width
		v.Height = s.Height
		v.BitRate = s.BitRate
		v.FrameRate = s.FrameRate
		v.Rotation = s.Rotation
		v.Codec = s.Codec
	}
	return v
}

func (h *Hub) summaryLocked(d *Device) DeviceSummary {
	info := d.Info
	sum := DeviceSummary{
		ID:               d.ID,
		Name:             info.DeviceName,
		Model:            info.Model,
		Manufacturer:     info.Manufacturer,
		Brand:            info.Brand,
		AndroidVersion:   info.AndroidVersion,
		SDKInt:           info.SDKInt,
		AppVersion:       info.AppVersion,
		AppVersionCode:   info.AppVersionCode,
		PrivilegeMode:    info.PrivilegeMode,
		PrivilegeSummary: info.PrivilegeSummary,
		Screen:           info.Screen,
		KernelVersion:    info.KernelVersion,
		Capabilities:     info.Capabilities,
		Locale:           info.Locale,
		Online:           d.Online,
		RemoteAddr:       d.RemoteAddr,
		ConnectedAt:      d.ConnectedAt,
		LastSeenAt:       d.LastSeenAt,
		LastOnlineAt:     d.LastOnlineAt,
		Terminals:        []TerminalSession{},
		ScreenState:      screenViewLocked(d),
		Status:           d.StatusRaw,
		StatusAt:         d.StatusAt,
		Transfers:        h.transfersLocked(d),
	}
	if sum.Name == "" {
		sum.Name = info.Model
	}
	if sum.Name == "" {
		sum.Name = "Android 设备"
	}
	for _, t := range d.terminals {
		cp := *t
		sum.Terminals = append(sum.Terminals, cp)
	}
	return sum
}

func (h *Hub) transfersLocked(d *Device) []TransferView {
	out := make([]TransferView, 0, len(d.transferOrder))
	for i := len(d.transferOrder) - 1; i >= 0; i-- {
		if tv, ok := d.transfers[d.transferOrder[i]]; ok {
			out = append(out, *tv)
		}
	}
	return out
}

// ListDevices 返回全部设备摘要（在线在前，其次按最后在线时间倒序）。
func (h *Hub) ListDevices() []DeviceSummary {
	h.mu.Lock()
	defer h.mu.Unlock()
	out := make([]DeviceSummary, 0, len(h.devices))
	for _, d := range h.devices {
		out = append(out, h.summaryLocked(d))
	}
	// 简单排序：在线优先，其次 LastOnlineAt 倒序
	for i := 1; i < len(out); i++ {
		for j := i; j > 0; j-- {
			a, b := out[j-1], out[j]
			swap := false
			if !a.Online && b.Online {
				swap = true
			} else if a.Online == b.Online && a.LastOnlineAt < b.LastOnlineAt {
				swap = true
			}
			if !swap {
				break
			}
			out[j-1], out[j] = out[j], out[j-1]
		}
	}
	return out
}

// GetDevice 返回单台设备摘要。
func (h *Hub) GetDevice(id string) (DeviceSummary, bool) {
	h.mu.Lock()
	defer h.mu.Unlock()
	d, ok := h.devices[id]
	if !ok {
		return DeviceSummary{}, false
	}
	return h.summaryLocked(d), true
}

// DeviceTransfers 返回某设备的传输任务列表。
func (h *Hub) DeviceTransfers(id string) ([]TransferView, bool) {
	h.mu.Lock()
	defer h.mu.Unlock()
	d, ok := h.devices[id]
	if !ok {
		return nil, false
	}
	return h.transfersLocked(d), true
}

// ---------------------------------------------------------------------------
// 控制台二进制帧编码（服务端 → 浏览器，内部格式）
// ---------------------------------------------------------------------------
// kind=1 配置帧: [1][streamId u32][len u32][SPS/PPS]
// kind=2 视频帧: [2][streamId u32][flags u8][ptsUs i64][len u32][H.264 AU]
func encodeConsoleConfigPacket(streamID int, cfg []byte) []byte {
	out := make([]byte, 9+len(cfg))
	out[0] = 1
	binary.BigEndian.PutUint32(out[1:5], uint32(streamID))
	binary.BigEndian.PutUint32(out[5:9], uint32(len(cfg)))
	copy(out[9:], cfg)
	return out
}

func encodeConsoleFramePacket(streamID int, flags byte, ptsUs int64, au []byte) []byte {
	out := make([]byte, 18+len(au))
	out[0] = 2
	binary.BigEndian.PutUint32(out[1:5], uint32(streamID))
	out[5] = flags
	binary.BigEndian.PutUint64(out[6:14], uint64(ptsUs))
	binary.BigEndian.PutUint32(out[14:18], uint32(len(au)))
	copy(out[18:], au)
	return out
}

// ---------------------------------------------------------------------------
// 传输任务视图辅助
// ---------------------------------------------------------------------------

func (h *Hub) upsertTransferLocked(d *Device, tv TransferView) {
	now := time.Now().UnixMilli()
	if tv.StartedAt == 0 {
		tv.StartedAt = now
	}
	tv.UpdatedAt = now
	if existing, ok := d.transfers[tv.ID]; ok {
		// 保留创建信息
		tv.StartedAt = existing.StartedAt
		tv.Direction = existing.Direction
		if tv.Path == "" {
			tv.Path = existing.Path
		}
		if tv.Total == 0 {
			tv.Total = existing.Total
		}
	} else {
		d.transferOrder = append(d.transferOrder, tv.ID)
	}
	cp := tv
	d.transfers[tv.ID] = &cp
	// 最多保留最近 100 条任务记录
	for len(d.transferOrder) > 100 {
		old := d.transferOrder[0]
		d.transferOrder = d.transferOrder[1:]
		delete(d.transfers, old)
	}
}

// broadcastTransfer 向查看该设备的控制台推送任务快照。
func (h *Hub) broadcastTransfer(deviceID string, tv TransferView) {
	h.mu.Lock()
	targets := h.watchersLocked(deviceID)
	h.mu.Unlock()
	if len(targets) == 0 {
		return
	}
	h.sendEventTo(targets, map[string]any{"event": "transfer", "deviceId": deviceID, "transfer": tv})
}

// updateTransferLocked 修改任务视图并返回最新值（调用方持锁）。
func (h *Hub) updateTransferLocked(d *Device, id int, fn func(tv *TransferView)) (TransferView, bool) {
	tv, ok := d.transfers[id]
	if !ok {
		return TransferView{}, false
	}
	fn(tv)
	tv.UpdatedAt = time.Now().UnixMilli()
	return *tv, true
}

// HTTPError 是传输/安装端点可返回给 api 层的结构化错误。
type HTTPError struct {
	Status  int
	Code    string
	Message string
}

func (e *HTTPError) Error() string { return e.Message }

func httpErr(status int, code, msg string) *HTTPError {
	return &HTTPError{Status: status, Code: code, Message: msg}
}

// errFromProto 把设备返回的错误映射为 HTTPError。
func errFromProto(prefix string, e *proto.ErrorInfo) *HTTPError {
	if e == nil {
		return httpErr(502, proto.ErrInternal, prefix+"：设备返回未知错误")
	}
	status := 502
	switch e.Code {
	case proto.ErrBadRequest, proto.ErrInvalidPath, proto.ErrIsDirectory, proto.ErrNotDirectory,
		proto.ErrUnsupportedText, proto.ErrAlreadyExists, proto.ErrNotEmpty, proto.ErrResumeMismatch, proto.ErrBusy:
		status = 400
	case proto.ErrPermissionDenied, proto.ErrNoPrivilege:
		status = 403
	case proto.ErrNotFound:
		status = 404
	case proto.ErrTooManyTransfers:
		status = 429
	}
	msg := e.Message
	if msg == "" {
		msg = e.Code
	}
	return httpErr(status, e.Code, prefix+"："+msg)
}
