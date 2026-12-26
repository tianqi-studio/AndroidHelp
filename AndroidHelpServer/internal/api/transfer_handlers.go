package api

import (
	"encoding/json"
	"fmt"
	"net/http"
	"strconv"
	"strings"

	"androidhelp-server/internal/proto"
)

func (s *Server) handleDeviceWS(w http.ResponseWriter, r *http.Request) {
	authz := r.Header.Get("Authorization")
	token := ""
	if strings.HasPrefix(authz, "Bearer ") {
		token = strings.TrimSpace(strings.TrimPrefix(authz, "Bearer "))
	}
	if !s.Auth.CheckDeviceToken(token) {
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		w.Header().Set("Cache-Control", "no-store")
		w.WriteHeader(http.StatusUnauthorized)
		_ = json.NewEncoder(w).Encode(map[string]any{
			"ok":    false,
			"error": &proto.ErrorInfo{Code: proto.ErrAuthFailed, Message: "设备 Token 无效（请求头 Authorization: Bearer <token>）"},
		})
		return
	}
	s.Hub.HandleDeviceWS(w, r)
}

func (s *Server) handleConsoleWS(w http.ResponseWriter, r *http.Request) {
	sess := s.requireSession(w, r)
	if sess == nil {
		return
	}
	s.Hub.ServeConsoleWS(w, r, sess)
}

func (s *Server) handleDownload(w http.ResponseWriter, r *http.Request) {
	if s.requireSession(w, r) == nil {
		return
	}
	id := r.PathValue("id")
	q := r.URL.Query()
	var offset int64
	if v := q.Get("offset"); v != "" {
		n, err := strconv.ParseInt(v, 10, 64)
		if err != nil || n < 0 {
			writeErr(w, http.StatusBadRequest, proto.ErrBadRequest, "offset 参数非法")
			return
		}
		offset = n
	}
	if herr := s.Hub.ServeDownload(w, r, id, q.Get("path"), offset); herr != nil {
		writeErr(w, herr.Status, herr.Code, herr.Message)
	}
}

func isHex64(v string) bool {
	if len(v) != 64 {
		return false
	}
	for _, c := range v {
		if (c < '0' || c > '9') && (c < 'a' || c > 'f') {
			return false
		}
	}
	return true
}

func (s *Server) handleUpload(w http.ResponseWriter, r *http.Request) {
	if s.requireMutating(w, r) == nil {
		return
	}
	id := r.PathValue("id")
	q := r.URL.Query()
	reqPath := q.Get("path")
	var offset int64
	if v := q.Get("offset"); v != "" {
		n, err := strconv.ParseInt(v, 10, 64)
		if err != nil || n < 0 {
			writeErr(w, http.StatusBadRequest, proto.ErrBadRequest, "offset 参数非法")
			return
		}
		offset = n
	}
	overwrite := true
	if v := q.Get("overwrite"); v != "" {
		overwrite = !(v == "false" || v == "0")
	}
	shaHex := strings.ToLower(strings.TrimSpace(q.Get("sha256")))
	if shaHex != "" && !isHex64(shaHex) {
		writeErr(w, http.StatusBadRequest, proto.ErrBadRequest, "sha256 必须是 64 位十六进制")
		return
	}
	size := r.ContentLength
	if size < 0 {
		writeErr(w, http.StatusLengthRequired, proto.ErrBadRequest, "上传请求必须携带 Content-Length")
		return
	}
	if size > s.maxUploadBytes() {
		writeErr(w, http.StatusRequestEntityTooLarge, proto.ErrBadRequest,
			fmt.Sprintf("文件超过服务端上限 %d MB", s.Cfg.MaxUploadMB))
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, s.maxUploadBytes()+1)
	if herr := s.Hub.HandleUpload(w, r, id, reqPath, offset, overwrite, shaHex, size); herr != nil {
		writeErr(w, herr.Status, herr.Code, herr.Message)
	}
}

func (s *Server) handleInstall(w http.ResponseWriter, r *http.Request) {
	if s.requireMutating(w, r) == nil {
		return
	}
	id := r.PathValue("id")
	fileName := strings.TrimSpace(r.URL.Query().Get("fileName"))
	size := r.ContentLength
	if size <= 0 {
		writeErr(w, http.StatusLengthRequired, proto.ErrBadRequest, "安装 APK 需要携带 Content-Length 且大小大于 0")
		return
	}
	if size > s.maxUploadBytes() {
		writeErr(w, http.StatusRequestEntityTooLarge, proto.ErrBadRequest,
			fmt.Sprintf("APK 超过服务端上限 %d MB", s.Cfg.MaxUploadMB))
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, s.maxUploadBytes()+1)
	if herr := s.Hub.HandleInstall(w, r, id, fileName, size); herr != nil {
		writeErr(w, herr.Status, herr.Code, herr.Message)
	}
}
