// Package proto 定义 AndroidHelp 客户端 ↔ 服务端协议（version 1）。
// 所有字段名、类型与二进制帧布局严格对应 docs/PROTOCOL.md。
package proto

import (
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"sync/atomic"
	"time"
)

const ProtocolVersion = 1

// 帧与大小限制（PROTOCOL.md §1.2 / §3.1）
const (
	MaxTextFrameSize   = 2 << 20 // 2 MiB
	MaxBinaryFrameSize = 1 << 20 // 1 MiB（含 12 字节帧头）
	FrameHeaderSize    = 12
	MaxBinaryPayload   = MaxBinaryFrameSize - FrameHeaderSize
)

// 二进制帧类型（PROTOCOL.md §3.2）
const (
	FrameScreenFrame       byte = 0x01
	FrameScreenCodecConfig byte = 0x02
	FrameTerminalInput     byte = 0x10
	FrameTerminalOutput    byte = 0x11
	FrameFileDownloadData  byte = 0x20
	FrameFileUploadData    byte = 0x21
	FrameAppInstallData    byte = 0x22
)

// 二进制帧 flags（PROTOCOL.md §3.3）
const (
	FlagKeyFrame byte = 0x01
)

// 错误码（PROTOCOL.md §2.2）
const (
	ErrBadRequest             = "E_BAD_REQUEST"
	ErrUnknownType            = "E_UNKNOWN_TYPE"
	ErrUnsupportedVersion     = "E_UNSUPPORTED_VERSION"
	ErrUnsupported            = "E_UNSUPPORTED"
	ErrInternal               = "E_INTERNAL"
	ErrTimeout                = "E_TIMEOUT"
	ErrBusy                   = "E_BUSY"
	ErrCancelled              = "E_CANCELLED"
	ErrAuthFailed             = "E_AUTH_FAILED"
	ErrNoPrivilege            = "E_NO_PRIVILEGE"
	ErrPermissionDenied       = "E_PERMISSION_DENIED"
	ErrSessionNotFound        = "E_SESSION_NOT_FOUND"
	ErrScreenPermissionNeeded = "E_SCREEN_PERMISSION_REQUIRED"
	ErrScreenAlreadyRunning   = "E_SCREEN_ALREADY_RUNNING"
	ErrScreenNotRunning       = "E_SCREEN_NOT_RUNNING"
	ErrScreenUnavailable      = "E_SCREEN_UNAVAILABLE"
	ErrEncoderError           = "E_ENCODER_ERROR"
	ErrUnsupportedText        = "E_UNSUPPORTED_TEXT"
	ErrInputFailed            = "E_INPUT_FAILED"
	ErrNotFound               = "E_NOT_FOUND"
	ErrAlreadyExists          = "E_ALREADY_EXISTS"
	ErrInvalidPath            = "E_INVALID_PATH"
	ErrIsDirectory            = "E_IS_DIRECTORY"
	ErrNotDirectory           = "E_NOT_DIRECTORY"
	ErrNotEmpty               = "E_NOT_EMPTY"
	ErrIO                     = "E_IO"
	ErrTooManyTransfers       = "E_TOO_MANY_TRANSFERS"
	ErrTransferNotFound       = "E_TRANSFER_NOT_FOUND"
	ErrResumeMismatch         = "E_RESUME_MISMATCH"
	ErrChecksumMismatch       = "E_CHECKSUM_MISMATCH"
	ErrInstallFailed          = "E_INSTALL_FAILED"
	ErrInstallNotFound        = "E_INSTALL_NOT_FOUND"
	ErrPackageNotFound        = "E_PACKAGE_NOT_FOUND"
)

// 服务端 ↔ 控制台（浏览器）内部错误码（不属于设备协议）
const (
	ErrDeviceOffline = "E_DEVICE_OFFLINE"
	ErrUnauthorized  = "E_UNAUTHORIZED"
)

// 消息类型（PROTOCOL.md §4 ~ §9）
const (
	MsgHello           = "hello"
	MsgHelloAck        = "hello.ack"
	MsgPing            = "ping"
	MsgPong            = "pong"
	MsgDeviceInfo      = "device.info"
	MsgDeviceInfoGet   = "device.info.get"
	MsgDeviceStatus    = "device.status"
	MsgDeviceStatusGet = "device.status.get"

	MsgTerminalOpen   = "terminal.open"
	MsgTerminalResize = "terminal.resize"
	MsgTerminalClose  = "terminal.close"
	MsgTerminalExit   = "terminal.exit"

	MsgScreenStart    = "screen.start"
	MsgScreenStop     = "screen.stop"
	MsgScreenKeyframe = "screen.keyframe"
	MsgScreenConfig   = "screen.config"
	MsgScreenStopped  = "screen.stopped"

	MsgInputTouch = "input.touch"
	MsgInputTap   = "input.tap"
	MsgInputSwipe = "input.swipe"
	MsgInputText  = "input.text"
	MsgInputKey   = "input.key"
	MsgInputError = "input.error"

	MsgFileList           = "file.list"
	MsgFileStat           = "file.stat"
	MsgFileMkdir          = "file.mkdir"
	MsgFileRename         = "file.rename"
	MsgFileDelete         = "file.delete"
	MsgFileDownloadStart  = "file.download.start"
	MsgFileDownloadCancel = "file.download.cancel"
	MsgFileUploadStart    = "file.upload.start"
	MsgFileUploadComplete = "file.upload.complete"
	MsgFileUploadCancel   = "file.upload.cancel"
	MsgFileTransferProg   = "file.transfer.progress"
	MsgFileTransferDone   = "file.transfer.complete"
	MsgFileTransferFailed = "file.transfer.failed"

	MsgAppList            = "app.list"
	MsgAppInstallStart    = "app.install.start"
	MsgAppInstallComplete = "app.install.complete"
	MsgAppInstallCancel   = "app.install.cancel"
	MsgAppInstallProg     = "app.install.progress"
	MsgAppUninstall       = "app.uninstall"
	MsgAppForceStop       = "app.forceStop"
	MsgAppLaunch          = "app.launch"
	MsgAppSetEnabled      = "app.setEnabled"
)

// ErrorInfo 对应信封 error 对象。
type ErrorInfo struct {
	Code    string `json:"code"`
	Message string `json:"message"`
	Details string `json:"details,omitempty"`
}

func (e *ErrorInfo) Error() string {
	if e == nil {
		return ""
	}
	if e.Message != "" {
		return e.Code + ": " + e.Message
	}
	return e.Code
}

// Envelope 文本帧统一信封（PROTOCOL.md §2）。
type Envelope struct {
	Version int             `json:"version"`
	ID      string          `json:"id"`
	Type    string          `json:"type"`
	ReqID   string          `json:"reqId,omitempty"`
	TS      int64           `json:"ts,omitempty"`
	OK      *bool           `json:"ok,omitempty"`
	Payload json.RawMessage `json:"payload,omitempty"`
	Error   *ErrorInfo      `json:"error,omitempty"`
}

// IsResponse 判断是否为响应（带 reqId 与 ok）。
func (e *Envelope) IsResponse() bool { return e.ReqID != "" && e.OK != nil }

// IsOK 返回响应是否成功。
func (e *Envelope) IsOK() bool { return e.OK != nil && *e.OK }

var idSeq atomic.Uint64

// NewID 生成服务端消息 id（srv-1、srv-2 …）。
func NewID() string {
	return fmt.Sprintf("srv-%d", idSeq.Add(1))
}

func marshalPayload(payload any) json.RawMessage {
	if payload == nil {
		return nil
	}
	if raw, ok := payload.(json.RawMessage); ok {
		if len(raw) == 0 {
			return nil
		}
		return raw
	}
	b, err := json.Marshal(payload)
	if err != nil {
		return nil
	}
	return b
}

// NewRequest 构造服务端发出的请求信封。
func NewRequest(id, typ string, payload any) *Envelope {
	return &Envelope{
		Version: ProtocolVersion,
		ID:      id,
		Type:    typ,
		TS:      time.Now().UnixMilli(),
		Payload: marshalPayload(payload),
	}
}

// NewEvent 构造事件信封（无 reqId/ok）。
func NewEvent(id, typ string, payload any) *Envelope {
	return &Envelope{
		Version: ProtocolVersion,
		ID:      id,
		Type:    typ,
		TS:      time.Now().UnixMilli(),
		Payload: marshalPayload(payload),
	}
}

// NewResponse 构造成功响应（type 与对应请求相同）。
func NewResponse(reqID, typ string, payload any) *Envelope {
	ok := true
	return &Envelope{
		Version: ProtocolVersion,
		ID:      NewID(),
		Type:    typ,
		ReqID:   reqID,
		TS:      time.Now().UnixMilli(),
		OK:      &ok,
		Payload: marshalPayload(payload),
	}
}

// NewErrorResponse 构造失败响应（payload 省略）。
func NewErrorResponse(reqID, typ, code, message, details string) *Envelope {
	ok := false
	if code == "" {
		code = ErrInternal
	}
	return &Envelope{
		Version: ProtocolVersion,
		ID:      NewID(),
		Type:    typ,
		ReqID:   reqID,
		TS:      time.Now().UnixMilli(),
		OK:      &ok,
		Error:   &ErrorInfo{Code: code, Message: message, Details: details},
	}
}

// ---------------------------------------------------------------------------
// Payload 结构体
// ---------------------------------------------------------------------------

type ScreenInfo struct {
	Width      int `json:"width"`
	Height     int `json:"height"`
	DensityDpi int `json:"densityDpi"`
	Rotation   int `json:"rotation"`
}

// DeviceInfo 对应 hello.payload / device.info / device.info.get 响应。
type DeviceInfo struct {
	DeviceName       string     `json:"deviceName"`
	Model            string     `json:"model"`
	Manufacturer     string     `json:"manufacturer"`
	Brand            string     `json:"brand"`
	AndroidVersion   string     `json:"androidVersion"`
	SDKInt           int        `json:"sdkInt"`
	AppVersion       string     `json:"appVersion"`
	AppVersionCode   int64      `json:"appVersionCode"`
	PrivilegeMode    string     `json:"privilegeMode"`
	PrivilegeSummary string     `json:"privilegeSummary"`
	Screen           ScreenInfo `json:"screen"`
	KernelVersion    string     `json:"kernelVersion"`
	ProtocolVersion  int        `json:"protocolVersion"`
	Capabilities     []string   `json:"capabilities"`
	Locale           string     `json:"locale,omitempty"`
}

type HelloAckPayload struct {
	ServerVersion       string `json:"serverVersion,omitempty"`
	SessionID           string `json:"sessionId,omitempty"`
	HeartbeatIntervalMs int    `json:"heartbeatIntervalMs,omitempty"`
	MaxFileChunkSize    int    `json:"maxFileChunkSize,omitempty"`
}

type PongPayload struct {
	TS       int64 `json:"ts"`
	ServerTs int64 `json:"serverTs"`
}

// DeviceStatus 对应 device.status 事件 payload（也可透传原 JSON）。
type DeviceStatus struct {
	Timestamp      int64         `json:"timestamp"`
	Battery        BatteryStatus `json:"battery"`
	CPU            CPUStatus     `json:"cpu"`
	Memory         MemoryStatus  `json:"memory"`
	Storage        StorageStatus `json:"storage"`
	Network        NetworkStatus `json:"network"`
	Screen         ScreenStatus  `json:"screen"`
	UptimeSeconds  int64         `json:"uptimeSeconds"`
	Model          string        `json:"model"`
	AndroidVersion string        `json:"androidVersion"`
	SDKInt         int           `json:"sdkInt"`
	PrivilegeMode  string        `json:"privilegeMode"`
}

type BatteryStatus struct {
	Percent      int      `json:"percent"`
	Charging     bool     `json:"charging"`
	Plugged      string   `json:"plugged"`
	TemperatureC *float64 `json:"temperatureC,omitempty"`
	VoltageMv    *int     `json:"voltageMv,omitempty"`
	Health       string   `json:"health"`
}

type CPUStatus struct {
	UsagePercent *float64 `json:"usagePercent,omitempty"`
	Cores        int      `json:"cores"`
	Load1        *float64 `json:"load1,omitempty"`
	Load5        *float64 `json:"load5,omitempty"`
	Load15       *float64 `json:"load15,omitempty"`
}

type MemoryStatus struct {
	TotalBytes     int64   `json:"totalBytes"`
	AvailableBytes int64   `json:"availableBytes"`
	UsedBytes      int64   `json:"usedBytes"`
	UsagePercent   float64 `json:"usagePercent"`
}

type StorageStatus struct {
	TotalBytes   int64   `json:"totalBytes"`
	FreeBytes    int64   `json:"freeBytes"`
	UsedBytes    int64   `json:"usedBytes"`
	UsagePercent float64 `json:"usagePercent"`
}

type NetworkStatus struct {
	Connected bool     `json:"connected"`
	Type      string   `json:"type"`
	IPv4      []string `json:"ipv4"`
	IPv6      []string `json:"ipv6"`
}

type ScreenStatus struct {
	On       bool `json:"on"`
	Locked   bool `json:"locked"`
	Rotation int  `json:"rotation"`
	Width    int  `json:"width"`
	Height   int  `json:"height"`
}

type TerminalOpenPayload struct {
	Cols  int    `json:"cols,omitempty"`
	Rows  int    `json:"rows,omitempty"`
	Shell string `json:"shell,omitempty"`
}

type TerminalOpenedPayload struct {
	SessionID     int    `json:"sessionId"`
	Cols          int    `json:"cols"`
	Rows          int    `json:"rows"`
	Shell         string `json:"shell"`
	PrivilegeMode string `json:"privilegeMode"`
}

type TerminalResizePayload struct {
	SessionID int `json:"sessionId"`
	Cols      int `json:"cols"`
	Rows      int `json:"rows"`
}

type TerminalClosePayload struct {
	SessionID int `json:"sessionId"`
}

type TerminalExitPayload struct {
	SessionID int `json:"sessionId"`
	ExitCode  int `json:"exitCode"`
	Signal    int `json:"signal"`
}

type ScreenStartPayload struct {
	Scale     string `json:"scale,omitempty"`
	BitRate   int    `json:"bitRate,omitempty"`
	FrameRate int    `json:"frameRate,omitempty"`
}

type ScreenStartedPayload struct {
	StreamID  int    `json:"streamId"`
	Width     int    `json:"width"`
	Height    int    `json:"height"`
	BitRate   int    `json:"bitRate"`
	FrameRate int    `json:"frameRate"`
	Codec     string `json:"codec"`
	Rotation  int    `json:"rotation"`
}

type ScreenRefPayload struct {
	StreamID *int `json:"streamId,omitempty"`
}

type ScreenConfigPayload struct {
	StreamID  int `json:"streamId"`
	Width     int `json:"width"`
	Height    int `json:"height"`
	Rotation  int `json:"rotation"`
	BitRate   int `json:"bitRate"`
	FrameRate int `json:"frameRate"`
}

type ScreenStoppedPayload struct {
	StreamID int    `json:"streamId"`
	Reason   string `json:"reason"`
	Message  string `json:"message,omitempty"`
}

type InputTouchPayload struct {
	Action string  `json:"action"`
	X      float64 `json:"x"`
	Y      float64 `json:"y"`
}

type InputResultPayload struct {
	Key    string `json:"key,omitempty"`
	Output string `json:"output,omitempty"`
}

type InputErrorPayload struct {
	Action  string `json:"action"`
	Code    string `json:"code"`
	Message string `json:"message"`
}

type FileEntry struct {
	Name    string `json:"name"`
	Path    string `json:"path"`
	Type    string `json:"type"`
	Size    int64  `json:"size"`
	MtimeMs int64  `json:"mtimeMs"`
	Mode    string `json:"mode"`
}

type FileListPayload struct {
	Path    string      `json:"path"`
	Entries []FileEntry `json:"entries"`
}

type FileStatPayload struct {
	Path       string `json:"path"`
	Type       string `json:"type"`
	Size       int64  `json:"size"`
	MtimeMs    int64  `json:"mtimeMs"`
	Mode       string `json:"mode"`
	Readable   bool   `json:"readable"`
	Writable   bool   `json:"writable"`
	Executable bool   `json:"executable"`
}

type FileMkdirResult struct {
	Path string `json:"path"`
}

type FileRenameResult struct {
	Src string `json:"src"`
	Dst string `json:"dst"`
}

type FileDeleteResult struct {
	Path    string `json:"path"`
	Deleted int    `json:"deleted"`
}

type FileDownloadStartPayload struct {
	Path      string `json:"path"`
	Offset    int64  `json:"offset,omitempty"`
	ChunkSize int    `json:"chunkSize,omitempty"`
}

type FileDownloadStartResult struct {
	TransferID int    `json:"transferId"`
	Path       string `json:"path"`
	Size       int64  `json:"size"`
	Offset     int64  `json:"offset"`
	ChunkSize  int    `json:"chunkSize"`
}

type FileDownloadCancelPayload struct {
	TransferID int `json:"transferId"`
}

type FileUploadStartPayload struct {
	Path      string `json:"path"`
	Size      int64  `json:"size"`
	Offset    int64  `json:"offset,omitempty"`
	Overwrite *bool  `json:"overwrite,omitempty"`
	SHA256    string `json:"sha256,omitempty"`
	ChunkSize int    `json:"chunkSize,omitempty"`
}

type FileUploadStartResult struct {
	TransferID int    `json:"transferId"`
	Path       string `json:"path"`
	Offset     int64  `json:"offset"`
	ChunkSize  int    `json:"chunkSize"`
	TempPath   string `json:"tempPath"`
}

type FileUploadCompletePayload struct {
	TransferID int    `json:"transferId"`
	SHA256     string `json:"sha256,omitempty"`
}

type FileUploadResult struct {
	Path   string `json:"path"`
	Size   int64  `json:"size"`
	SHA256 string `json:"sha256,omitempty"`
}

type FileUploadCancelPayload struct {
	TransferID int   `json:"transferId"`
	DeleteTemp *bool `json:"deleteTemp,omitempty"`
}

type TransferProgressPayload struct {
	TransferID  int     `json:"transferId"`
	Direction   string  `json:"direction"`
	Path        string  `json:"path"`
	Transferred int64   `json:"transferred"`
	Total       int64   `json:"total"`
	Percent     float64 `json:"percent"`
}

type TransferDonePayload struct {
	TransferID int    `json:"transferId"`
	Direction  string `json:"direction"`
	Path       string `json:"path"`
	Size       int64  `json:"size"`
	SHA256     string `json:"sha256,omitempty"`
}

type TransferFailedPayload struct {
	TransferID int    `json:"transferId"`
	Direction  string `json:"direction"`
	Path       string `json:"path"`
	Code       string `json:"code"`
	Message    string `json:"message"`
}

type AppInfo struct {
	PackageName string  `json:"packageName"`
	Label       string  `json:"label"`
	VersionName *string `json:"versionName"`
	VersionCode int64   `json:"versionCode"`
	IsSystem    bool    `json:"isSystem"`
	Enabled     bool    `json:"enabled"`
}

type AppListPayload struct {
	Apps []AppInfo `json:"apps"`
}

type AppInstallStartPayload struct {
	FileName string `json:"fileName,omitempty"`
	Size     int64  `json:"size"`
	SHA256   string `json:"sha256,omitempty"`
}

type AppInstallStartResult struct {
	InstallID int `json:"installId"`
	ChunkSize int `json:"chunkSize"`
}

type AppInstallProgressPayload struct {
	InstallID int   `json:"installId"`
	Received  int64 `json:"received"`
	Total     int64 `json:"total"`
}

type AppInstallCompletePayload struct {
	InstallID int `json:"installId"`
}

type AppInstallResult struct {
	InstallID   int     `json:"installId"`
	Success     bool    `json:"success"`
	PackageName *string `json:"packageName,omitempty"`
	Message     *string `json:"message,omitempty"`
}

type AppInstallCancelPayload struct {
	InstallID int `json:"installId"`
}

type AppOpPayload struct {
	PackageName string `json:"packageName"`
	KeepData    bool   `json:"keepData,omitempty"`
	Activity    string `json:"activity,omitempty"`
	Enabled     *bool  `json:"enabled,omitempty"`
}

type AppOpResult struct {
	Success bool    `json:"success"`
	Output  string  `json:"output,omitempty"`
	Message *string `json:"message,omitempty"`
}

// ---------------------------------------------------------------------------
// 二进制帧
// ---------------------------------------------------------------------------

// Frame 二进制帧（12 字节大端帧头 + payload）。
type Frame struct {
	Type      byte
	Flags     byte
	Reserved  uint16
	ChannelID uint32
	Payload   []byte
}

var (
	ErrFrameTooShort  = errors.New("二进制帧长度不足 12 字节")
	ErrFrameBadLength = errors.New("二进制帧 payloadLen 与实际长度不符")
	ErrFrameTooLarge  = errors.New("二进制帧超过 1 MiB 上限")
)

// DecodeFrame 解析二进制帧；违反约束时返回错误（调用方应丢弃该帧并记日志，不断线）。
func DecodeFrame(b []byte) (Frame, error) {
	if len(b) < FrameHeaderSize {
		return Frame{}, ErrFrameTooShort
	}
	payloadLen := binary.BigEndian.Uint32(b[8:12])
	if payloadLen > MaxBinaryPayload {
		return Frame{}, ErrFrameTooLarge
	}
	if int(payloadLen) != len(b)-FrameHeaderSize {
		return Frame{}, ErrFrameBadLength
	}
	f := Frame{
		Type:      b[0],
		Flags:     b[1],
		Reserved:  binary.BigEndian.Uint16(b[2:4]),
		ChannelID: binary.BigEndian.Uint32(b[4:8]),
	}
	if payloadLen > 0 {
		f.Payload = make([]byte, payloadLen)
		copy(f.Payload, b[FrameHeaderSize:])
	}
	return f, nil
}

// Encode 把帧编码为字节切片。
func (f Frame) Encode() []byte {
	out := make([]byte, FrameHeaderSize+len(f.Payload))
	out[0] = f.Type
	out[1] = f.Flags
	binary.BigEndian.PutUint16(out[2:4], f.Reserved)
	binary.BigEndian.PutUint32(out[4:8], f.ChannelID)
	binary.BigEndian.PutUint32(out[8:12], uint32(len(f.Payload)))
	copy(out[FrameHeaderSize:], f.Payload)
	return out
}

// EncodeOffsetFrame 构造「int64 offset(大端) + data」负载的数据帧
// （FILE_DOWNLOAD_DATA / FILE_UPLOAD_DATA / APP_INSTALL_DATA 共用布局）。
func EncodeOffsetFrame(typ byte, channelID uint32, offset int64, data []byte) []byte {
	payloadLen := 8 + len(data)
	out := make([]byte, FrameHeaderSize+payloadLen)
	out[0] = typ
	binary.BigEndian.PutUint32(out[8:12], uint32(payloadLen))
	binary.BigEndian.PutUint32(out[4:8], channelID)
	binary.BigEndian.PutUint64(out[12:20], uint64(offset))
	copy(out[20:], data)
	return out
}

// SplitOffsetPayload 解析「int64 offset + data」负载。
func SplitOffsetPayload(payload []byte) (offset int64, data []byte, ok bool) {
	if len(payload) < 8 {
		return 0, nil, false
	}
	return int64(binary.BigEndian.Uint64(payload[0:8])), payload[8:], true
}

// ScreenFramePayload 解析 SCREEN_FRAME 的 ptsUs + AU。
func ScreenFramePayload(payload []byte) (ptsUs int64, au []byte, ok bool) {
	if len(payload) < 8 {
		return 0, nil, false
	}
	return int64(binary.BigEndian.Uint64(payload[0:8])), payload[8:], true
}
