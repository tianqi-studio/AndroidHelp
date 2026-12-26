package hub

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"mime"
	"net/http"
	"path"
	"strconv"
	"strings"
	"sync"
	"time"

	"androidhelp-server/internal/proto"
)

const (
	defaultChunkSize = 256 * 1024
	minChunkSize     = 16 * 1024
	maxChunkSize     = 512 * 1024
	uploadQueueWait  = 20 * time.Second
	slowClientWait   = 5 * time.Second
)

func humanBytes(n int64) string {
	if n < 1024 {
		return fmt.Sprintf("%d B", n)
	}
	units := []string{"KB", "MB", "GB", "TB"}
	v := float64(n)
	for _, u := range units {
		v /= 1024
		if v < 1024 {
			if v >= 100 {
				return fmt.Sprintf("%.0f %s", v, u)
			}
			return fmt.Sprintf("%.1f %s", v, u)
		}
	}
	return fmt.Sprintf("%.1f PB", v/1024)
}

func clampChunk(n int) int {
	if n < minChunkSize || n > maxChunkSize {
		return defaultChunkSize
	}
	return n
}

func writeHubJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func (h *Hub) onlineConn(deviceID string) (*Device, *deviceConn, *HTTPError) {
	h.mu.Lock()
	defer h.mu.Unlock()
	d, ok := h.devices[deviceID]
	if !ok {
		return nil, nil, httpErr(404, proto.ErrNotFound, "设备不存在")
	}
	if d.conn == nil || !d.Online {
		return nil, nil, httpErr(503, proto.ErrDeviceOffline, "设备已离线")
	}
	return d, d.conn, nil
}

func (h *Hub) httpErrFromReqErr(err error) *HTTPError {
	switch {
	case errors.Is(err, errDeviceOffline):
		return httpErr(503, proto.ErrDeviceOffline, "设备已离线")
	case errors.Is(err, errRequestTimeout):
		return httpErr(504, proto.ErrTimeout, "设备响应超时")
	case errors.Is(err, context.Canceled), errors.Is(err, context.DeadlineExceeded):
		return httpErr(499, proto.ErrCancelled, "请求已取消")
	default:
		return httpErr(502, proto.ErrInternal, "请求设备失败："+err.Error())
	}
}

func validAbsPath(p string) bool {
	return strings.HasPrefix(p, "/") && !strings.ContainsRune(p, 0)
}

// ===========================================================================
// 下载（设备 → 服务端 → 浏览器）
// ===========================================================================

// dlChunk 一个下载数据块。
type dlChunk struct {
	offset int64
	data   []byte
}

// DownloadTask 一次进行中的下载任务。
type DownloadTask struct {
	TransferID  int
	DeviceID    string
	Path        string
	Total       int64
	StartOffset int64
	ChunkSize   int

	// ExpectedOffset 仅在设备读循环中访问（单 goroutine）
	ExpectedOffset int64

	chunks   chan dlChunk
	done     chan struct{}
	doneOnce sync.Once

	mu     sync.Mutex
	status string // running | completed | failed | cancelled
	errMsg string
	sha256 string
}

func newDownloadTask(deviceID string, res proto.FileDownloadStartResult) *DownloadTask {
	return &DownloadTask{
		TransferID: res.TransferID, DeviceID: deviceID, Path: res.Path, Total: res.Size,
		StartOffset: res.Offset, ExpectedOffset: res.Offset, ChunkSize: clampChunk(res.ChunkSize),
		chunks: make(chan dlChunk, 32), done: make(chan struct{}), status: "running",
	}
}

func (t *DownloadTask) finish(status, errMsg string) bool {
	t.mu.Lock()
	changed := false
	if t.status == "running" {
		t.status = status
		t.errMsg = errMsg
		changed = true
	}
	t.mu.Unlock()
	t.doneOnce.Do(func() { close(t.done) })
	return changed
}

func (t *DownloadTask) finalize(status, errMsg string, size int64, sha string) bool {
	t.mu.Lock()
	changed := false
	if t.status == "running" {
		t.status = status
		t.errMsg = errMsg
		changed = true
	}
	if size > 0 {
		t.Total = size
	}
	if sha != "" {
		t.sha256 = sha
	}
	t.mu.Unlock()
	t.doneOnce.Do(func() { close(t.done) })
	return changed
}

func (t *DownloadTask) fail(msg string) bool { return t.finalize("failed", msg, 0, "") }
func (t *DownloadTask) stop()                { t.doneOnce.Do(func() { close(t.done) }) }

func (t *DownloadTask) state() (string, string) {
	t.mu.Lock()
	defer t.mu.Unlock()
	return t.status, t.errMsg
}

func (t *DownloadTask) push(c dlChunk, timeout time.Duration) bool {
	tm := time.NewTimer(timeout)
	defer tm.Stop()
	select {
	case t.chunks <- c:
		return true
	case <-t.done:
		return false
	case <-tm.C:
		t.fail("浏览器接收过慢，下载超时")
		return false
	}
}

// finishDownload 由 HTTP 下载处理器在收尾时调用：移除活跃任务并更新视图/广播/记录日志。
// status: completed | failed | cancelled
func (h *Hub) finishDownload(deviceID string, task *DownloadTask, status, errMsg, logAction, logResult, logDetail string, notifyDevice bool) {
	task.mu.Lock()
	sha := task.sha256
	total := task.Total
	task.mu.Unlock()
	if status == "completed" && sha != "" {
		logDetail += " sha256=" + sha
	}
	task.finalize(status, errMsg, 0, sha)

	h.mu.Lock()
	d := h.devices[deviceID]
	var tv TransferView
	var tvOK bool
	var watchers []*Console
	if d != nil {
		if cur, ok := d.downloads[task.TransferID]; ok && cur == task {
			delete(d.downloads, task.TransferID)
		}
		tv, tvOK = h.updateTransferLocked(d, task.TransferID, func(v *TransferView) {
			if v.Status != "running" {
				return
			}
			if status == "completed" {
				v.Status = "completed"
				if total > 0 {
					v.Total = total
				}
				v.Transferred = v.Total
				v.Error = ""
			} else {
				v.Status = status
				v.Error = errMsg
			}
		})
		watchers = h.watchersLocked(deviceID)
	}
	h.mu.Unlock()

	if tvOK {
		h.sendEventTo(watchers, map[string]any{"event": "transfer", "deviceId": deviceID, "transfer": tv})
	}
	if logAction != "" {
		h.LogOpForDevice(logAction, deviceID, logResult, logDetail)
	}
	if notifyDevice {
		h.notifyDownloadCancel(deviceID, task.TransferID)
	}
}

func (h *Hub) notifyDownloadCancel(deviceID string, transferID int) {
	h.mu.Lock()
	d := h.devices[deviceID]
	var conn *deviceConn
	if d != nil {
		conn = d.conn
	}
	h.mu.Unlock()
	if conn == nil {
		return
	}
	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		_, _ = conn.Request(ctx, proto.MsgFileDownloadCancel, proto.FileDownloadCancelPayload{TransferID: transferID}, 10*time.Second, nil)
	}()
}

// handleDownloadFrame 设备读循环中处理 0x20 FILE_DOWNLOAD_DATA。
func (h *Hub) handleDownloadFrame(c *deviceConn, f proto.Frame) {
	id := int(f.ChannelID)
	offset, data, ok := proto.SplitOffsetPayload(f.Payload)
	if !ok {
		log.Printf("[download] 设备 %s 下数据块 payload 非法(transferId=%d)，已丢弃", c.deviceID, id)
		return
	}
	h.mu.Lock()
	d, exists := h.devices[c.deviceID]
	if !exists || d.conn != c {
		h.mu.Unlock()
		return
	}
	task := d.downloads[id]
	h.mu.Unlock()
	if task == nil {
		return // 已取消/已完成的迟到数据块
	}
	if offset != task.ExpectedOffset {
		msg := fmt.Sprintf("设备数据块偏移不连续（期望 %d，收到 %d）", task.ExpectedOffset, offset)
		task.fail(msg)
		return
	}
	task.ExpectedOffset = offset + int64(len(data))
	// push 返回 false 时：要么任务已结束（HTTP 处理器收尾），要么浏览器过慢已标记失败（处理器同样会收尾）
	_ = task.push(dlChunk{offset: offset, data: data}, slowClientWait)
}

// ServeDownload 处理浏览器下载请求：流式转发设备数据。只有在写响应头之前才可能返回 HTTPError。
func (h *Hub) ServeDownload(w http.ResponseWriter, r *http.Request, deviceID, reqPath string, offset int64) *HTTPError {
	if !validAbsPath(reqPath) {
		return httpErr(400, proto.ErrInvalidPath, "下载失败：路径必须是设备绝对路径")
	}
	if offset < 0 {
		return httpErr(400, proto.ErrBadRequest, "下载失败：offset 不能为负")
	}
	d, conn, herr := h.onlineConn(deviceID)
	if herr != nil {
		return herr
	}

	var task *DownloadTask
	hook := func(env *proto.Envelope) {
		var res proto.FileDownloadStartResult
		if err := json.Unmarshal(env.Payload, &res); err != nil || res.TransferID == 0 || res.ChunkSize < 0 || res.Size < 0 {
			return
		}
		if res.Path == "" {
			res.Path = reqPath
		}
		if res.Offset != offset {
			return
		}
		t := newDownloadTask(deviceID, res)
		h.mu.Lock()
		if d.conn == conn {
			d.downloads[res.TransferID] = t
			h.upsertTransferLocked(d, TransferView{
				ID: res.TransferID, Direction: "download", Path: res.Path, Total: res.Size,
				Transferred: res.Offset, Status: "running",
			})
		}
		h.mu.Unlock()
		task = t
	}

	startEnv, err := conn.Request(r.Context(), proto.MsgFileDownloadStart, proto.FileDownloadStartPayload{
		Path: reqPath, Offset: offset, ChunkSize: defaultChunkSize,
	}, 20*time.Second, hook)
	if err != nil {
		if r.Context().Err() != nil {
			return nil
		}
		return h.httpErrFromReqErr(err)
	}
	if !startEnv.IsOK() {
		return errFromProto("下载失败", startEnv.Error)
	}
	var res proto.FileDownloadStartResult
	if err := json.Unmarshal(startEnv.Payload, &res); err != nil || res.TransferID == 0 {
		return httpErr(502, proto.ErrInternal, "下载失败：设备响应格式非法")
	}
	if task == nil || task.TransferID != res.TransferID {
		// 正常情况下 hook 已登记；若 hook 未通过（如偏移不一致），这里清理并返回错误
		if res.Offset != offset {
			h.notifyDownloadCancel(deviceID, res.TransferID)
			return httpErr(502, proto.ErrIO, "下载失败：设备返回的起始偏移与请求不一致")
		}
		// 兜底：手动登记
		t := newDownloadTask(deviceID, res)
		h.mu.Lock()
		if d.conn == conn {
			d.downloads[res.TransferID] = t
			h.upsertTransferLocked(d, TransferView{
				ID: res.TransferID, Direction: "download", Path: res.Path, Total: res.Size,
				Transferred: res.Offset, Status: "running",
			})
		}
		h.mu.Unlock()
		task = t
	}
	if res.Size < res.Offset {
		h.finishDownload(deviceID, task, "failed", "文件大小非法", "file.download", "失败", reqPath+"：设备返回的文件大小非法", false)
		return httpErr(502, proto.ErrIO, "下载失败：设备返回的文件大小非法")
	}

	// 通知前端任务开始
	h.broadcastTransferSnapshot(deviceID, res.TransferID)
	h.LogOpForDevice("file.download", deviceID, "开始",
		fmt.Sprintf("%s（%s，offset=%d）", res.Path, humanBytes(res.Size-res.Offset), res.Offset))

	total := res.Size - res.Offset
	hdr := w.Header()
	hdr.Set("Content-Type", "application/octet-stream")
	name := path.Base(res.Path)
	if name == "" || name == "." || name == "/" {
		name = "download.bin"
	}
	if cd := mime.FormatMediaType("attachment", map[string]string{"filename": name}); cd != "" {
		hdr.Set("Content-Disposition", cd)
	} else {
		hdr.Set("Content-Disposition", `attachment; filename="download.bin"`)
	}
	hdr.Set("Content-Length", strconv.FormatInt(total, 10))
	hdr.Set("Cache-Control", "no-store")
	hdr.Set("X-Content-Type-Options", "nosniff")
	w.WriteHeader(http.StatusOK)
	flusher, _ := w.(http.Flusher)
	if flusher != nil {
		flusher.Flush()
	}

	var written int64
	clientGone := false
	writeChunk := func(ch dlChunk) bool {
		if ch.offset != res.Offset+written {
			return false
		}
		n, werr := w.Write(ch.data)
		written += int64(n)
		if werr != nil || n < len(ch.data) {
			return false
		}
		if flusher != nil {
			flusher.Flush()
		}
		return true
	}

loop:
	for {
		select {
		case ch := <-task.chunks:
			if !writeChunk(ch) {
				clientGone = true
				break loop
			}
		case <-task.done:
			// 先把已缓冲的数据块写完
			for {
				select {
				case ch := <-task.chunks:
					if !writeChunk(ch) {
						clientGone = true
						break loop
					}
				default:
					break loop
				}
			}
		case <-r.Context().Done():
			clientGone = true
			break loop
		}
	}

	st, em := task.state()
	if clientGone {
		h.finishDownload(deviceID, task, "cancelled", "浏览器中断下载", "file.download", "已取消",
			fmt.Sprintf("%s（已传输 %s / %s）", res.Path, humanBytes(written), humanBytes(total)), true)
		return nil
	}
	if st == "completed" && written == total {
		h.finishDownload(deviceID, task, "completed", "", "file.download", "成功",
			fmt.Sprintf("%s（%s）", res.Path, humanBytes(written)), false)
		return nil
	}
	if st == "completed" {
		em = fmt.Sprintf("数据长度不完整（收到 %d / 期望 %d 字节）", written, total)
	}
	if em == "" {
		em = "下载失败"
	}
	h.finishDownload(deviceID, task, "failed", em, "file.download", "失败", fmt.Sprintf("%s：%s", res.Path, em), st != "completed")
	return nil
}

// broadcastTransferSnapshot 向查看该设备的控制台推送任务最新快照。
func (h *Hub) broadcastTransferSnapshot(deviceID string, id int) {
	h.mu.Lock()
	d := h.devices[deviceID]
	var tv TransferView
	var ok bool
	var watchers []*Console
	if d != nil {
		if v, exists := d.transfers[id]; exists {
			tv = *v
			ok = true
			watchers = h.watchersLocked(deviceID)
		}
	}
	h.mu.Unlock()
	if ok {
		h.sendEventTo(watchers, map[string]any{"event": "transfer", "deviceId": deviceID, "transfer": tv})
	}
}

// ===========================================================================
// 上传（浏览器 → 服务端 → 设备）
// ===========================================================================

// UploadTask 一次进行中的上传任务。
type UploadTask struct {
	TransferID int
	DeviceID   string
	Path       string
	Size       int64
	Offset     int64
	TempPath   string
	ChunkSize  int

	done     chan struct{}
	doneOnce sync.Once

	mu     sync.Mutex
	status string // running | completed | failed | cancelled
	errMsg string
}

func newUploadTask(deviceID string, res proto.FileUploadStartResult, size int64) *UploadTask {
	return &UploadTask{
		TransferID: res.TransferID, DeviceID: deviceID, Path: res.Path, Size: size, Offset: res.Offset,
		TempPath: res.TempPath, ChunkSize: clampChunk(res.ChunkSize),
		done: make(chan struct{}), status: "running",
	}
}

func (t *UploadTask) finish(status, errMsg string) bool {
	t.mu.Lock()
	changed := false
	if t.status == "running" {
		t.status = status
		t.errMsg = errMsg
		changed = true
	}
	t.mu.Unlock()
	t.doneOnce.Do(func() { close(t.done) })
	return changed
}

func (t *UploadTask) fail(msg string) bool   { return t.finish("failed", msg) }
func (t *UploadTask) cancel(msg string) bool { return t.finish("cancelled", msg) }
func (t *UploadTask) complete() bool         { return t.finish("completed", "") }
func (t *UploadTask) stop()                  { t.doneOnce.Do(func() { close(t.done) }) }

func (t *UploadTask) state() (string, string) {
	t.mu.Lock()
	defer t.mu.Unlock()
	return t.status, t.errMsg
}

// taskContext 返回随任务结束而取消的 context。
func taskContext(parent context.Context, done <-chan struct{}) (context.Context, context.CancelFunc) {
	ctx, cancel := context.WithCancel(parent)
	go func() {
		select {
		case <-done:
			cancel()
		case <-ctx.Done():
		}
	}()
	return ctx, cancel
}

// finishUpload 移除活跃上传任务并更新视图/广播/日志。
func (h *Hub) finishUpload(deviceID string, task *UploadTask, status, errMsg, logResult, logDetail string, notifyDevice bool) {
	h.mu.Lock()
	d := h.devices[deviceID]
	var tv TransferView
	var tvOK bool
	var watchers []*Console
	if d != nil {
		if cur, ok := d.uploads[task.TransferID]; ok && cur == task {
			delete(d.uploads, task.TransferID)
		}
		tv, tvOK = h.updateTransferLocked(d, task.TransferID, func(v *TransferView) {
			if v.Status != "running" {
				return
			}
			switch status {
			case "completed":
				v.Status = "completed"
				v.Transferred = v.Total
				v.Error = ""
			default:
				v.Status = status
				v.Error = errMsg
			}
		})
		watchers = h.watchersLocked(deviceID)
	}
	h.mu.Unlock()

	switch status {
	case "completed":
		task.complete()
	case "cancelled":
		task.cancel(errMsg)
	default:
		task.fail(errMsg)
	}
	if tvOK {
		h.sendEventTo(watchers, map[string]any{"event": "transfer", "deviceId": deviceID, "transfer": tv})
	}
	if logResult != "" {
		h.LogOpForDevice("file.upload", deviceID, logResult, logDetail)
	}
	if notifyDevice {
		h.mu.Lock()
		var conn *deviceConn
		if dd := h.devices[deviceID]; dd != nil {
			conn = dd.conn
		}
		h.mu.Unlock()
		if conn != nil {
			id := task.TransferID
			go func() {
				ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
				defer cancel()
				dt := true
				_, _ = conn.Request(ctx, proto.MsgFileUploadCancel, proto.FileUploadCancelPayload{TransferID: id, DeleteTemp: &dt}, 10*time.Second, nil)
			}()
		}
	}
}

// HandleUpload 流式接收浏览器上传并转发给设备。
func (h *Hub) HandleUpload(w http.ResponseWriter, r *http.Request, deviceID, reqPath string, offset int64, overwrite bool, shaHex string, size int64) *HTTPError {
	if !validAbsPath(reqPath) {
		return httpErr(400, proto.ErrInvalidPath, "上传失败：路径必须是设备绝对路径")
	}
	if offset < 0 || size < offset {
		return httpErr(400, proto.ErrBadRequest, "上传失败：offset 或 size 非法")
	}
	d, conn, herr := h.onlineConn(deviceID)
	if herr != nil {
		return herr
	}

	var task *UploadTask
	hook := func(env *proto.Envelope) {
		var res proto.FileUploadStartResult
		if err := json.Unmarshal(env.Payload, &res); err != nil || res.TransferID == 0 {
			return
		}
		if res.Path == "" {
			res.Path = reqPath
		}
		t := newUploadTask(deviceID, res, size)
		h.mu.Lock()
		if d.conn == conn {
			d.uploads[res.TransferID] = t
			h.upsertTransferLocked(d, TransferView{
				ID: res.TransferID, Direction: "upload", Path: res.Path, Total: size,
				Transferred: res.Offset, Status: "running",
			})
		}
		h.mu.Unlock()
		task = t
	}

	ow := overwrite
	startEnv, err := conn.Request(r.Context(), proto.MsgFileUploadStart, proto.FileUploadStartPayload{
		Path: reqPath, Size: size, Offset: offset, Overwrite: &ow, SHA256: shaHex, ChunkSize: defaultChunkSize,
	}, 25*time.Second, hook)
	if err != nil {
		if r.Context().Err() != nil {
			return nil
		}
		return h.httpErrFromReqErr(err)
	}
	if !startEnv.IsOK() {
		return errFromProto("上传失败", startEnv.Error)
	}
	var res proto.FileUploadStartResult
	if err := json.Unmarshal(startEnv.Payload, &res); err != nil || res.TransferID == 0 {
		return httpErr(502, proto.ErrInternal, "上传失败：设备响应格式非法")
	}
	if res.Offset != offset {
		if task != nil {
			h.finishUpload(deviceID, task, "failed", "设备返回的起始偏移与请求不一致", "失败", reqPath+"：起始偏移不一致", true)
		} else {
			dt := true
			go func() {
				ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
				defer cancel()
				_, _ = conn.Request(ctx, proto.MsgFileUploadCancel, proto.FileUploadCancelPayload{TransferID: res.TransferID, DeleteTemp: &dt}, 10*time.Second, nil)
			}()
		}
		return httpErr(502, proto.ErrIO, "上传失败：设备返回的起始偏移与请求不一致")
	}
	if task == nil {
		t := newUploadTask(deviceID, res, size)
		h.mu.Lock()
		if d.conn == conn {
			d.uploads[res.TransferID] = t
			h.upsertTransferLocked(d, TransferView{
				ID: res.TransferID, Direction: "upload", Path: res.Path, Total: size,
				Transferred: res.Offset, Status: "running",
			})
		}
		h.mu.Unlock()
		task = t
	}
	chunkSize := task.ChunkSize
	h.broadcastTransferSnapshot(deviceID, res.TransferID)
	h.LogOpForDevice("file.upload", deviceID, "开始",
		fmt.Sprintf("%s（%s）", res.Path, humanBytes(size-offset)))

	var sent int64
	failUpload := func(code, msg, logResult string) *HTTPError {
		st, _ := task.state()
		logDetail := fmt.Sprintf("%s（已发送 %s / %s）：%s", res.Path, humanBytes(sent), humanBytes(size-offset), msg)
		if st == "running" {
			h.finishUpload(deviceID, task, "failed", msg, logResult, logDetail, true)
		} else if st == "failed" {
			h.finishUpload(deviceID, task, "failed", taskErrMsg(task), logResult, logDetail, false)
		}
		return httpErr(502, code, "上传失败："+msg)
	}

	ctx, cancelCtx := taskContext(r.Context(), task.done)
	defer cancelCtx()

	buf := make([]byte, chunkSize)
	curOffset := res.Offset

	for curOffset < size {
		// 设备侧提前失败？
		if st, em := task.state(); st != "running" {
			if st == "cancelled" {
				return httpErr(409, proto.ErrCancelled, "上传已取消")
			}
			return failUpload(proto.ErrIO, "设备中止了上传："+em, "失败")
		}
		if r.Context().Err() != nil {
			h.finishUpload(deviceID, task, "cancelled", "浏览器中断上传", "已取消",
				fmt.Sprintf("%s（已发送 %s / %s）", res.Path, humanBytes(sent), humanBytes(size-offset)), true)
			return nil
		}
		want := int64(len(buf))
		if rem := size - curOffset; rem < want {
			want = rem
		}
		n, rerr := io.ReadFull(r.Body, buf[:want])
		if n > 0 {
			frame := proto.EncodeOffsetFrame(proto.FrameFileUploadData, uint32(res.TransferID), curOffset, buf[:n])
			if serr := conn.SendBinary(ctx, frame, uploadQueueWait); serr != nil {
				st, em := task.state()
				if st == "failed" {
					detail := em
					if detail == "" {
						detail = "设备中止了上传"
					}
					return failUpload(proto.ErrIO, detail, "失败")
				}
				if st == "cancelled" {
					return httpErr(409, proto.ErrCancelled, "上传已取消")
				}
				if r.Context().Err() != nil {
					h.finishUpload(deviceID, task, "cancelled", "浏览器中断上传", "已取消",
						fmt.Sprintf("%s（已发送 %s / %s）", res.Path, humanBytes(sent), humanBytes(size-offset)), true)
					return nil
				}
				if errors.Is(serr, errDeviceOffline) {
					return failUpload(proto.ErrDeviceOffline, "设备连接已断开", "失败")
				}
				return failUpload(proto.ErrTimeout, "发送数据到设备超时", "失败")
			}
			curOffset += int64(n)
			sent += int64(n)
		}
		if rerr != nil {
			if errors.Is(rerr, io.EOF) || errors.Is(rerr, io.ErrUnexpectedEOF) {
				break
			}
			if r.Context().Err() != nil {
				h.finishUpload(deviceID, task, "cancelled", "浏览器中断上传", "已取消",
					fmt.Sprintf("%s（已发送 %s / %s）", res.Path, humanBytes(sent), humanBytes(size-offset)), true)
				return nil
			}
			return failUpload(proto.ErrIO, "读取上传数据失败："+rerr.Error(), "失败")
		}
	}
	if curOffset != size {
		msg := fmt.Sprintf("上传数据不完整（已接收 %d / 共 %d 字节）", curOffset, size)
		h.finishUpload(deviceID, task, "cancelled", msg, "失败",
			fmt.Sprintf("%s：%s", res.Path, msg), true)
		return httpErr(400, proto.ErrIO, "上传失败："+msg)
	}

	// 全部数据已入队：发送 complete 并等待设备校验/落盘
	completeTimeout := 60*time.Second + time.Duration(size/(1024*1024))*time.Second
	if completeTimeout > 600*time.Second {
		completeTimeout = 600 * time.Second
	}
	compEnv, cerr := conn.Request(r.Context(), proto.MsgFileUploadComplete, proto.FileUploadCompletePayload{TransferID: res.TransferID}, completeTimeout, nil)
	if cerr != nil {
		if r.Context().Err() != nil {
			h.finishUpload(deviceID, task, "cancelled", "浏览器中断上传", "已取消",
				fmt.Sprintf("%s（数据已发送，等待设备确认时取消）", res.Path), true)
			return nil
		}
		herr2 := h.httpErrFromReqErr(cerr)
		if st, em := task.state(); st == "failed" {
			return failUpload(proto.ErrIO, em, "失败")
		}
		h.finishUpload(deviceID, task, "failed", herr2.Message, "失败", res.Path+"："+herr2.Message, false)
		return herr2
	}
	if !compEnv.IsOK() {
		herr2 := errFromProto("上传失败", compEnv.Error)
		em := herr2.Message
		if compEnv.Error != nil && compEnv.Error.Code == proto.ErrIO {
			em = "设备报告上传不完整（可续传）"
		}
		h.finishUpload(deviceID, task, "failed", em, "失败", res.Path+"："+em, false)
		return herr2
	}
	var result proto.FileUploadResult
	_ = json.Unmarshal(compEnv.Payload, &result)
	if result.Path == "" {
		result.Path = res.Path
	}
	if result.Size == 0 {
		result.Size = size
	}
	h.finishUpload(deviceID, task, "completed", "", "成功",
		fmt.Sprintf("%s（%s）", result.Path, humanBytes(size)), false)
	writeHubJSON(w, http.StatusOK, map[string]any{
		"ok": true, "transferId": res.TransferID, "path": result.Path, "size": result.Size, "sha256": result.SHA256,
	})
	return nil
}

func taskErrMsg(t *UploadTask) string {
	_, em := t.state()
	if em == "" {
		return "上传失败"
	}
	return em
}

// handleTransferFailedForUpload 设备上报 file.transfer.failed（上传方向）时由读循环调用。
func (h *Hub) handleTransferFailedForUpload(c *deviceConn, p TransferFailedPayload) {
	h.mu.Lock()
	d, ok := h.devices[c.deviceID]
	if !ok || d.conn != c {
		h.mu.Unlock()
		return
	}
	task := d.uploads[p.TransferID]
	if task == nil {
		h.mu.Unlock()
		return
	}
	msg := p.Message
	if msg == "" {
		msg = p.Code
	}
	if msg == "" {
		msg = "设备中止了上传"
	}
	changed := task.fail(msg)
	if changed {
		delete(d.uploads, p.TransferID)
	}
	tv, tvOK := h.updateTransferLocked(d, p.TransferID, func(v *TransferView) {
		if v.Status == "running" {
			v.Status = "failed"
			v.Error = msg
		}
	})
	watchers := h.watchersLocked(c.deviceID)
	h.mu.Unlock()
	if changed {
		if tvOK {
			h.sendEventTo(watchers, map[string]any{"event": "transfer", "deviceId": c.deviceID, "transfer": tv})
		}
		h.LogOpForDevice("file.upload", c.deviceID, "失败", fmt.Sprintf("%s：%s", task.Path, msg))
	}
}

// TransferEventPayload 是 file.transfer.* 事件的通用解析结构。
type TransferEventPayload struct {
	TransferID  int     `json:"transferId"`
	Direction   string  `json:"direction"`
	Path        string  `json:"path"`
	Transferred int64   `json:"transferred"`
	Total       int64   `json:"total"`
	Percent     float64 `json:"percent"`
	Size        int64   `json:"size"`
	SHA256      string  `json:"sha256"`
	Code        string  `json:"code"`
	Message     string  `json:"message"`
}

// TransferFailedPayload 用于上传失败事件处理。
type TransferFailedPayload struct {
	TransferID int
	Code       string
	Message    string
}

// handleTransferEvent 处理设备发来的 file.transfer.progress / complete / failed 事件。
func (h *Hub) handleTransferEvent(c *deviceConn, typ string, raw json.RawMessage) {
	var p TransferEventPayload
	if err := json.Unmarshal(raw, &p); err != nil {
		return
	}
	switch typ {
	case proto.MsgFileTransferProg:
		h.mu.Lock()
		d, ok := h.devices[c.deviceID]
		if !ok || d.conn != c {
			h.mu.Unlock()
			return
		}
		tv, tvOK := h.updateTransferLocked(d, p.TransferID, func(v *TransferView) {
			if v.Status != "running" {
				return
			}
			if p.Transferred > v.Transferred {
				v.Transferred = p.Transferred
			}
			if v.Total == 0 && p.Total > 0 {
				v.Total = p.Total
			}
			if v.Path == "" && p.Path != "" {
				v.Path = p.Path
			}
		})
		watchers := h.watchersLocked(c.deviceID)
		h.mu.Unlock()
		if tvOK {
			h.sendEventTo(watchers, map[string]any{"event": "transfer", "deviceId": c.deviceID, "transfer": tv})
		}
	case proto.MsgFileTransferDone:
		if p.Direction != "download" {
			return
		}
		h.mu.Lock()
		d, ok := h.devices[c.deviceID]
		if !ok || d.conn != c {
			h.mu.Unlock()
			return
		}
		task := d.downloads[p.TransferID]
		h.mu.Unlock()
		if task != nil {
			task.finalize("completed", "", p.Size, p.SHA256)
		}
	case proto.MsgFileTransferFailed:
		if p.Direction == "upload" {
			h.handleTransferFailedForUpload(c, TransferFailedPayload{TransferID: p.TransferID, Code: p.Code, Message: p.Message})
			return
		}
		h.mu.Lock()
		d, ok := h.devices[c.deviceID]
		if !ok || d.conn != c {
			h.mu.Unlock()
			return
		}
		task := d.downloads[p.TransferID]
		h.mu.Unlock()
		if task != nil {
			msg := p.Message
			if msg == "" {
				msg = p.Code
			}
			if msg == "" {
				msg = "下载失败"
			}
			task.finalize("failed", msg, 0, "")
		}
	}
}

// ===========================================================================
// APK 流式安装（浏览器 → 服务端 → 设备）
// ===========================================================================

// InstallTask 一次进行中的 APK 安装任务。
type InstallTask struct {
	InstallID int
	DeviceID  string
	FileName  string
	Size      int64
	ChunkSize int

	done     chan struct{}
	doneOnce sync.Once

	mu       sync.Mutex
	status   string // running | completed | failed | cancelled
	errMsg   string
	received int64
}

func newInstallTask(deviceID string, res proto.AppInstallStartResult, fileName string, size int64) *InstallTask {
	return &InstallTask{
		InstallID: res.InstallID, DeviceID: deviceID, FileName: fileName, Size: size,
		ChunkSize: clampChunk(res.ChunkSize), done: make(chan struct{}), status: "running",
	}
}

func (t *InstallTask) finish(status, errMsg string) bool {
	t.mu.Lock()
	changed := false
	if t.status == "running" {
		t.status = status
		t.errMsg = errMsg
		changed = true
	}
	t.mu.Unlock()
	t.doneOnce.Do(func() { close(t.done) })
	return changed
}

func (t *InstallTask) fail(msg string) bool   { return t.finish("failed", msg) }
func (t *InstallTask) cancel(msg string) bool { return t.finish("cancelled", msg) }
func (t *InstallTask) complete() bool         { return t.finish("completed", "") }
func (t *InstallTask) stop()                  { t.doneOnce.Do(func() { close(t.done) }) }

func (t *InstallTask) state() (string, string) {
	t.mu.Lock()
	defer t.mu.Unlock()
	return t.status, t.errMsg
}

func (t *InstallTask) setReceived(n int64) {
	t.mu.Lock()
	if n > t.received {
		t.received = n
	}
	t.mu.Unlock()
}

// finishInstall 移除活跃安装任务并更新视图/广播/日志。
func (h *Hub) finishInstall(deviceID string, task *InstallTask, status, errMsg, logResult, logDetail string, notifyDevice bool) {
	h.mu.Lock()
	d := h.devices[deviceID]
	var tv TransferView
	var tvOK bool
	var watchers []*Console
	if d != nil {
		if cur, ok := d.installs[task.InstallID]; ok && cur == task {
			delete(d.installs, task.InstallID)
		}
		tv, tvOK = h.updateTransferLocked(d, task.InstallID, func(v *TransferView) {
			if v.Status != "running" {
				return
			}
			switch status {
			case "completed":
				v.Status = "completed"
				v.Transferred = v.Total
				v.Error = ""
			default:
				v.Status = status
				v.Error = errMsg
			}
		})
		watchers = h.watchersLocked(deviceID)
	}
	h.mu.Unlock()

	switch status {
	case "completed":
		task.complete()
	case "cancelled":
		task.cancel(errMsg)
	default:
		task.fail(errMsg)
	}
	if tvOK {
		h.sendEventTo(watchers, map[string]any{"event": "transfer", "deviceId": deviceID, "transfer": tv})
	}
	if logResult != "" {
		h.LogOpForDevice("app.install", deviceID, logResult, logDetail)
	}
	if notifyDevice {
		h.mu.Lock()
		var conn *deviceConn
		if dd := h.devices[deviceID]; dd != nil {
			conn = dd.conn
		}
		h.mu.Unlock()
		if conn != nil {
			id := task.InstallID
			go func() {
				ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
				defer cancel()
				_, _ = conn.Request(ctx, proto.MsgAppInstallCancel, proto.AppInstallCancelPayload{InstallID: id}, 10*time.Second, nil)
			}()
		}
	}
}

// HandleInstall 流式接收 APK 并转发给设备安装。
func (h *Hub) HandleInstall(w http.ResponseWriter, r *http.Request, deviceID, fileName string, size int64) *HTTPError {
	if size <= 0 {
		return httpErr(400, proto.ErrBadRequest, "安装失败：APK 大小必须大于 0")
	}
	if strings.TrimSpace(fileName) == "" {
		fileName = "app.apk"
	}
	d, conn, herr := h.onlineConn(deviceID)
	if herr != nil {
		return herr
	}

	// 同一时刻只允许一个安装任务
	h.mu.Lock()
	if len(d.installs) > 0 {
		h.mu.Unlock()
		return httpErr(400, proto.ErrBusy, "安装失败：该设备已有 APK 安装任务进行中")
	}
	h.mu.Unlock()

	var task *InstallTask
	hook := func(env *proto.Envelope) {
		var res proto.AppInstallStartResult
		if err := json.Unmarshal(env.Payload, &res); err != nil || res.InstallID == 0 {
			return
		}
		t := newInstallTask(deviceID, res, fileName, size)
		h.mu.Lock()
		if d.conn == conn {
			d.installs[res.InstallID] = t
			h.upsertTransferLocked(d, TransferView{
				ID: res.InstallID, Direction: "install", Path: fileName, Total: size,
				Transferred: 0, Status: "running",
			})
		}
		h.mu.Unlock()
		task = t
	}

	startEnv, err := conn.Request(r.Context(), proto.MsgAppInstallStart, proto.AppInstallStartPayload{
		FileName: fileName, Size: size,
	}, 20*time.Second, hook)
	if err != nil {
		if r.Context().Err() != nil {
			return nil
		}
		return h.httpErrFromReqErr(err)
	}
	if !startEnv.IsOK() {
		return errFromProto("安装失败", startEnv.Error)
	}
	var res proto.AppInstallStartResult
	if err := json.Unmarshal(startEnv.Payload, &res); err != nil || res.InstallID == 0 {
		return httpErr(502, proto.ErrInternal, "安装失败：设备响应格式非法")
	}
	if task == nil {
		t := newInstallTask(deviceID, res, fileName, size)
		h.mu.Lock()
		if d.conn == conn {
			d.installs[res.InstallID] = t
			h.upsertTransferLocked(d, TransferView{
				ID: res.InstallID, Direction: "install", Path: fileName, Total: size,
				Transferred: 0, Status: "running",
			})
		}
		h.mu.Unlock()
		task = t
	}
	h.broadcastTransferSnapshot(deviceID, res.InstallID)
	h.LogOpForDevice("app.install", deviceID, "开始", fmt.Sprintf("%s（%s）", fileName, humanBytes(size)))

	cleanupFailed := func(code, msg, logResult string) *HTTPError {
		st, _ := task.state()
		if st == "running" {
			h.finishInstall(deviceID, task, "failed", msg, logResult,
				fmt.Sprintf("%s：%s", fileName, msg), true)
		}
		return httpErr(502, code, "安装失败："+msg)
	}

	ctx, cancelCtx := taskContext(r.Context(), task.done)
	defer cancelCtx()

	buf := make([]byte, task.ChunkSize)
	var curOffset int64
	for curOffset < size {
		if st, em := task.state(); st != "running" {
			return cleanupFailed(proto.ErrIO, em, "失败")
		}
		if r.Context().Err() != nil {
			h.finishInstall(deviceID, task, "cancelled", "浏览器中断上传", "已取消", fileName+"（客户端取消）", true)
			return nil
		}
		want := int64(len(buf))
		if rem := size - curOffset; rem < want {
			want = rem
		}
		n, rerr := io.ReadFull(r.Body, buf[:want])
		if n > 0 {
			frame := proto.EncodeOffsetFrame(proto.FrameAppInstallData, uint32(res.InstallID), curOffset, buf[:n])
			if serr := conn.SendBinary(ctx, frame, uploadQueueWait); serr != nil {
				if st, em := task.state(); st != "running" && em != "" {
					return cleanupFailed(proto.ErrIO, em, "失败")
				}
				if r.Context().Err() != nil {
					h.finishInstall(deviceID, task, "cancelled", "浏览器中断上传", "已取消", fileName+"（客户端取消）", true)
					return nil
				}
				if errors.Is(serr, errDeviceOffline) {
					return cleanupFailed(proto.ErrDeviceOffline, "设备连接已断开", "失败")
				}
				return cleanupFailed(proto.ErrTimeout, "发送 APK 数据到设备超时", "失败")
			}
			curOffset += int64(n)
		}
		if rerr != nil {
			if errors.Is(rerr, io.EOF) || errors.Is(rerr, io.ErrUnexpectedEOF) {
				break
			}
			if r.Context().Err() != nil {
				h.finishInstall(deviceID, task, "cancelled", "浏览器中断上传", "已取消", fileName+"（客户端取消）", true)
				return nil
			}
			return cleanupFailed(proto.ErrIO, "读取上传数据失败："+rerr.Error(), "失败")
		}
	}
	if curOffset != size {
		msg := fmt.Sprintf("APK 数据不完整（已接收 %d / 共 %d 字节）", curOffset, size)
		h.finishInstall(deviceID, task, "cancelled", msg, "失败", fileName+"："+msg, true)
		return httpErr(400, proto.ErrIO, "安装失败："+msg)
	}

	// 等待设备 pm install（客户端最长 180 秒，这里给 240 秒余量）
	compEnv, cerr := conn.Request(r.Context(), proto.MsgAppInstallComplete, proto.AppInstallCompletePayload{InstallID: res.InstallID}, 240*time.Second, nil)
	if cerr != nil {
		if r.Context().Err() != nil {
			h.finishInstall(deviceID, task, "cancelled", "浏览器中断上传", "已取消", fileName+"（等待安装结果时取消）", true)
			return nil
		}
		st, em := task.state()
		if st != "running" && em != "" {
			return cleanupFailed(proto.ErrIO, em, "失败")
		}
		herr2 := h.httpErrFromReqErr(cerr)
		h.finishInstall(deviceID, task, "failed", herr2.Message, "失败", fileName+"："+herr2.Message, false)
		return herr2
	}
	if !compEnv.IsOK() {
		herr2 := errFromProto("安装失败", compEnv.Error)
		h.finishInstall(deviceID, task, "failed", herr2.Message, "失败", fileName+"："+herr2.Message, false)
		return herr2
	}
	var result proto.AppInstallResult
	if err := json.Unmarshal(compEnv.Payload, &result); err != nil {
		result = proto.AppInstallResult{InstallID: res.InstallID, Success: false, Message: strPtr("设备返回的安装结果无法解析")}
	}
	msg := ""
	if result.Message != nil {
		msg = *result.Message
	}
	if result.Success {
		h.finishInstall(deviceID, task, "completed", "", "成功", fmt.Sprintf("%s：%s", fileName, firstNonEmpty(msg, "Success")), false)
	} else {
		h.finishInstall(deviceID, task, "failed", firstNonEmpty(msg, "安装失败"), "失败",
			fmt.Sprintf("%s：%s", fileName, firstNonEmpty(msg, "安装失败")), false)
	}
	writeHubJSON(w, http.StatusOK, map[string]any{
		"ok": true, "installId": res.InstallID, "success": result.Success, "message": msg,
		"packageName": result.PackageName,
	})
	return nil
}

func strPtr(s string) *string { return &s }

func firstNonEmpty(vals ...string) string {
	for _, v := range vals {
		if strings.TrimSpace(v) != "" {
			return v
		}
	}
	return ""
}
