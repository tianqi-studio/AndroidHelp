package api

import (
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"strconv"
	"time"

	"androidhelp-server/internal/auth"
	"androidhelp-server/internal/proto"
)

func decodeJSON(w http.ResponseWriter, r *http.Request, v any, maxBytes int64) bool {
	if maxBytes <= 0 {
		maxBytes = 64 * 1024
	}
	r.Body = http.MaxBytesReader(w, r.Body, maxBytes)
	if err := json.NewDecoder(r.Body).Decode(v); err != nil {
		writeErr(w, http.StatusBadRequest, proto.ErrBadRequest, "请求体格式非法")
		return false
	}
	return true
}

func (s *Server) handleStatus(w http.ResponseWriter, r *http.Request) {
	writeOK(w, map[string]any{
		"initialized":     s.Auth.IsInitialized(),
		"version":         s.Version,
		"protocolVersion": proto.ProtocolVersion,
		"tlsEnabled":      s.Cfg.TLSEnabled(),
		"serverTime":      time.Now().UnixMilli(),
	})
}

func (s *Server) handleInit(w http.ResponseWriter, r *http.Request) {
	if !csrfOK(r) || !s.originOK(r) {
		writeErr(w, http.StatusForbidden, "E_CSRF", "请求校验失败")
		return
	}
	var req struct {
		InitCode string `json:"initCode"`
		Password string `json:"password"`
	}
	if !decodeJSON(w, r, &req, 4096) {
		return
	}
	if s.Auth.IsInitialized() {
		writeAuthErr(w, http.StatusConflict, auth.ErrAlreadyInitialized)
		return
	}
	ip := s.Hub.ClientIP(r)
	id, err := s.Auth.Init(req.InitCode, req.Password, ip)
	if err != nil {
		time.Sleep(250 * time.Millisecond)
		var ae *auth.Error
		if errors.As(err, &ae) {
			status := http.StatusBadRequest
			switch ae.Code {
			case "E_ALREADY_INITIALIZED":
				status = http.StatusConflict
			case "E_INTERNAL":
				status = http.StatusInternalServerError
			}
			s.Hub.LogOp("auth.init", "", "", "失败", "来源 "+ip+"："+ae.Message)
			writeAuthErr(w, status, ae)
			return
		}
		writeErr(w, http.StatusInternalServerError, proto.ErrInternal, "初始化失败")
		return
	}
	exp := time.Now().Add(time.Duration(s.Auth.SessionTTLDays()) * 24 * time.Hour)
	if sess, _ := s.Store.GetSession(id); sess != nil {
		exp = time.UnixMilli(sess.ExpiresAt)
	}
	s.setSessionCookie(w, r, id, exp)
	s.Hub.LogOp("auth.init", "", "", "成功", "首次初始化管理员密码（来源 "+ip+"）")
	writeOK(w, map[string]any{"initialized": true, "expiresAt": exp.UnixMilli()})
}

func (s *Server) handleLogin(w http.ResponseWriter, r *http.Request) {
	if !csrfOK(r) || !s.originOK(r) {
		writeErr(w, http.StatusForbidden, "E_CSRF", "请求校验失败")
		return
	}
	var req struct {
		Password string `json:"password"`
	}
	if !decodeJSON(w, r, &req, 4096) {
		return
	}
	ip := s.Hub.ClientIP(r)
	id, err := s.Auth.Login(req.Password, ip)
	if err != nil {
		time.Sleep(250 * time.Millisecond)
		var ae *auth.Error
		if errors.As(err, &ae) {
			status := http.StatusUnauthorized
			switch ae.Code {
			case "E_RATE_LIMITED":
				status = http.StatusTooManyRequests
			case "E_NOT_INITIALIZED":
				status = http.StatusConflict
			}
			s.Hub.LogOp("auth.login", "", "", "失败", fmt.Sprintf("来源 %s：%s", ip, ae.Message))
			writeAuthErr(w, status, ae)
			return
		}
		writeErr(w, http.StatusInternalServerError, proto.ErrInternal, "登录失败")
		return
	}
	exp := time.Now().Add(time.Duration(s.Auth.SessionTTLDays()) * 24 * time.Hour)
	if sess, _ := s.Store.GetSession(id); sess != nil {
		exp = time.UnixMilli(sess.ExpiresAt)
	}
	s.setSessionCookie(w, r, id, exp)
	s.Hub.LogOp("auth.login", "", "", "成功", "来源 "+ip)
	writeOK(w, map[string]any{"expiresAt": exp.UnixMilli()})
}

func (s *Server) handleLogout(w http.ResponseWriter, r *http.Request) {
	sess := s.requireMutating(w, r)
	if sess == nil {
		return
	}
	s.Auth.Logout(sess.ID)
	s.clearSessionCookie(w, r)
	s.Hub.LogOp("auth.logout", "", "", "成功", "退出登录（来源 "+s.Hub.ClientIP(r)+"）")
	writeOK(w, nil)
}

func (s *Server) handleMe(w http.ResponseWriter, r *http.Request) {
	sess := s.requireSession(w, r)
	if sess == nil {
		return
	}
	writeOK(w, map[string]any{
		"version":         s.Version,
		"protocolVersion": proto.ProtocolVersion,
		"session": map[string]any{
			"createdAt": sess.CreatedAt,
			"expiresAt": sess.ExpiresAt,
			"ip":        sess.IP,
		},
	})
}

func (s *Server) handleInfo(w http.ResponseWriter, r *http.Request) {
	if s.requireSession(w, r) == nil {
		return
	}
	writeOK(w, map[string]any{
		"version":         s.Version,
		"protocolVersion": proto.ProtocolVersion,
		"listenAddr":      s.Cfg.ListenAddr,
		"tlsEnabled":      s.Cfg.TLSEnabled(),
		"consoleUrls":     s.Addrs.ConsoleURLs,
		"deviceWsUrls":    s.Addrs.DeviceWSURL,
		"sessionTtlDays":  s.Auth.SessionTTLDays(),
		"heartbeatSec":    s.Cfg.HeartbeatIntervalSec,
		"maxUploadMB":     s.Cfg.MaxUploadMB,
		"trustProxy":      s.Cfg.TrustProxy,
		"serverTime":      time.Now().UnixMilli(),
	})
}

func (s *Server) handleDevices(w http.ResponseWriter, r *http.Request) {
	if s.requireSession(w, r) == nil {
		return
	}
	writeOK(w, map[string]any{"devices": s.Hub.ListDevices()})
}

func (s *Server) handleDevice(w http.ResponseWriter, r *http.Request) {
	if s.requireSession(w, r) == nil {
		return
	}
	id := r.PathValue("id")
	d, ok := s.Hub.GetDevice(id)
	if !ok {
		writeErr(w, http.StatusNotFound, proto.ErrNotFound, "设备不存在")
		return
	}
	writeOK(w, map[string]any{"device": d})
}

func (s *Server) handleDeviceTransfers(w http.ResponseWriter, r *http.Request) {
	if s.requireSession(w, r) == nil {
		return
	}
	id := r.PathValue("id")
	list, ok := s.Hub.DeviceTransfers(id)
	if !ok {
		writeErr(w, http.StatusNotFound, proto.ErrNotFound, "设备不存在")
		return
	}
	writeOK(w, map[string]any{"transfers": list})
}

func (s *Server) handleLogs(w http.ResponseWriter, r *http.Request) {
	if s.requireSession(w, r) == nil {
		return
	}
	q := r.URL.Query()
	limit, _ := strconv.Atoi(q.Get("limit"))
	if limit <= 0 || limit > 1000 {
		limit = 200
	}
	logs, err := s.Store.QueryLogs(limit, q.Get("deviceId"), q.Get("action"))
	if err != nil {
		writeErr(w, http.StatusInternalServerError, proto.ErrInternal, "读取操作日志失败")
		return
	}
	writeOK(w, map[string]any{"logs": logs})
}

func (s *Server) handleSettings(w http.ResponseWriter, r *http.Request) {
	if s.requireSession(w, r) == nil {
		return
	}
	writeOK(w, map[string]any{
		"deviceToken":     s.Auth.DeviceToken(),
		"sessionTtlDays":  s.Auth.SessionTTLDays(),
		"version":         s.Version,
		"protocolVersion": proto.ProtocolVersion,
		"listenAddr":      s.Cfg.ListenAddr,
		"tlsEnabled":      s.Cfg.TLSEnabled(),
		"consoleUrls":     s.Addrs.ConsoleURLs,
		"deviceWsUrls":    s.Addrs.DeviceWSURL,
		"dataDir":         s.DataDir,
		"configPath":      s.ConfigPath,
		"trustProxy":      s.Cfg.TrustProxy,
		"autoOpenBrowser": s.Cfg.AutoOpenBrowser,
	})
}

func authErrorStatus(code string) int {
	switch code {
	case "E_RATE_LIMITED":
		return http.StatusTooManyRequests
	case "E_BAD_CREDENTIALS":
		return http.StatusForbidden
	case "E_NOT_INITIALIZED", "E_ALREADY_INITIALIZED":
		return http.StatusConflict
	case "E_WEAK_PASSWORD", "E_BAD_INIT_CODE", "E_BAD_REQUEST":
		return http.StatusBadRequest
	default:
		return http.StatusInternalServerError
	}
}

func (s *Server) handleChangePassword(w http.ResponseWriter, r *http.Request) {
	sess := s.requireMutating(w, r)
	if sess == nil {
		return
	}
	var req struct {
		OldPassword string `json:"oldPassword"`
		NewPassword string `json:"newPassword"`
	}
	if !decodeJSON(w, r, &req, 4096) {
		return
	}
	if err := s.Auth.ChangePassword(req.OldPassword, req.NewPassword, sess.ID); err != nil {
		var ae *auth.Error
		if errors.As(err, &ae) {
			s.Hub.LogOp("settings.password", "", "", "失败", ae.Message)
			writeAuthErr(w, authErrorStatus(ae.Code), ae)
			return
		}
		writeErr(w, http.StatusInternalServerError, proto.ErrInternal, "修改密码失败")
		return
	}
	s.Hub.LogOp("settings.password", "", "", "成功", "管理员修改了密码（其它会话已失效）")
	writeOK(w, nil)
}

func (s *Server) handleSessionTTL(w http.ResponseWriter, r *http.Request) {
	if s.requireMutating(w, r) == nil {
		return
	}
	var req struct {
		Days int `json:"days"`
	}
	if !decodeJSON(w, r, &req, 1024) {
		return
	}
	if req.Days < 1 || req.Days > 30 {
		writeErr(w, http.StatusBadRequest, proto.ErrBadRequest, "会话有效期必须在 1~30 天之间")
		return
	}
	if err := s.Auth.SetSessionTTLDays(req.Days); err != nil {
		writeErr(w, http.StatusInternalServerError, proto.ErrInternal, "保存设置失败")
		return
	}
	s.Hub.LogOp("settings.session_ttl", "", "", "成功", fmt.Sprintf("会话有效期修改为 %d 天（对新登录生效）", req.Days))
	writeOK(w, map[string]any{"sessionTtlDays": req.Days})
}

func (s *Server) handleRegenerateToken(w http.ResponseWriter, r *http.Request) {
	if s.requireMutating(w, r) == nil {
		return
	}
	token, err := s.Auth.RegenerateDeviceToken()
	if err != nil {
		writeErr(w, http.StatusInternalServerError, proto.ErrInternal, "生成设备 Token 失败")
		return
	}
	n := s.Hub.DisconnectAllDevices("device_token_regenerated")
	s.Hub.LogOp("settings.device_token", "", "", "成功",
		fmt.Sprintf("重新生成设备接入 Token，已断开 %d 台在线设备", n))
	writeOK(w, map[string]any{"deviceToken": token, "disconnected": n})
}
