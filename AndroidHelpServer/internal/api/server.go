// Package api 提供 HTTP API、控制台 WebSocket 入口、设备 WebSocket 入口与内嵌静态前端服务。
package api

import (
	"encoding/json"
	"io/fs"
	"log"
	"net/http"
	"path"
	"strings"
	"time"

	"androidhelp-server/internal/auth"
	"androidhelp-server/internal/config"
	"androidhelp-server/internal/hub"
	"androidhelp-server/internal/proto"
	"androidhelp-server/internal/store"
	"androidhelp-server/web"
)

const (
	cookieName      = "ah_session"
	csrfHeaderName  = "X-Requested-With"
	csrfHeaderValue = "AndroidHelpConsole"
)

// Server 汇总 API 所需依赖。
type Server struct {
	Hub        *hub.Hub
	Auth       *auth.Manager
	Store      *store.Store
	Cfg        *config.Config
	Version    string
	StartAt    time.Time
	Addrs      config.AddressInfo
	DataDir    string
	ConfigPath string
	webFS      fs.FS
}

// New 创建 Server。
func New(h *hub.Hub, a *auth.Manager, st *store.Store, cfg *config.Config, version string, addrs config.AddressInfo, dataDir, configPath string) (*Server, error) {
	sub, err := fs.Sub(web.FS, ".")
	if err != nil {
		return nil, err
	}
	return &Server{
		Hub: h, Auth: a, Store: st, Cfg: cfg, Version: version,
		StartAt: time.Now(), Addrs: addrs, DataDir: dataDir, ConfigPath: configPath, webFS: sub,
	}, nil
}

// maxUploadBytes 单次上传上限。
func (s *Server) maxUploadBytes() int64 {
	return int64(s.Cfg.MaxUploadMB) * 1024 * 1024
}

// Handler 返回完整 HTTP 处理器（含路由与中间件）。
func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()

	// ---- 无需登录的接口 ----
	mux.HandleFunc("GET /api/status", s.handleStatus)
	mux.HandleFunc("POST /api/init", s.handleInit)
	mux.HandleFunc("POST /api/login", s.handleLogin)

	// ---- 需要登录的接口（处理函数内部校验 session） ----
	mux.HandleFunc("POST /api/logout", s.handleLogout)
	mux.HandleFunc("GET /api/me", s.handleMe)
	mux.HandleFunc("GET /api/info", s.handleInfo)
	mux.HandleFunc("GET /api/devices", s.handleDevices)
	mux.HandleFunc("GET /api/devices/{id}", s.handleDevice)
	mux.HandleFunc("GET /api/devices/{id}/transfers", s.handleDeviceTransfers)
	mux.HandleFunc("GET /api/devices/{id}/files/download", s.handleDownload)
	mux.HandleFunc("POST /api/devices/{id}/files/upload", s.handleUpload)
	mux.HandleFunc("POST /api/devices/{id}/apps/install", s.handleInstall)
	mux.HandleFunc("GET /api/logs", s.handleLogs)
	mux.HandleFunc("GET /api/settings", s.handleSettings)
	mux.HandleFunc("POST /api/settings/password", s.handleChangePassword)
	mux.HandleFunc("POST /api/settings/session-ttl", s.handleSessionTTL)
	mux.HandleFunc("POST /api/settings/device-token/regenerate", s.handleRegenerateToken)
	mux.HandleFunc("GET /api/console/ws", s.handleConsoleWS)

	// ---- 设备 WebSocket：根路径 /（"GET /{$}" 只精确匹配根路径，其余路径仍由下方静态前端处理）----
	// 根路径同时是控制台首页：仅带 "Upgrade: websocket" 的请求走设备接入，普通浏览器访问 / 仍返回控制台页面。
	mux.HandleFunc("GET /{$}", s.handleDeviceWSOrConsole)
	// 兼容别名：旧版 Android 客户端会把仅含 "/" 的地址自动补全成 "/ws"，该路由仅用于兼容，控制台与文档不再显示。
	mux.HandleFunc("GET /ws", s.handleDeviceWS)

	// ---- 未匹配的 /api/ 返回 JSON 404 ----
	mux.HandleFunc("/api/", func(w http.ResponseWriter, r *http.Request) {
		writeErr(w, http.StatusNotFound, "E_NOT_FOUND", "接口不存在")
	})

	// ---- 静态前端（go:embed） ----
	mux.HandleFunc("/", s.handleStatic)

	return s.middleware(mux)
}

// handleDeviceWSOrConsole 处理根路径 GET：根路径同时是控制台首页与设备 WebSocket 接入点。
// 带 "Upgrade: websocket" 的请求按设备接入处理（校验设备 Token 后升级）；普通浏览器请求返回控制台首页。
func (s *Server) handleDeviceWSOrConsole(w http.ResponseWriter, r *http.Request) {
	if strings.EqualFold(r.Header.Get("Upgrade"), "websocket") {
		s.handleDeviceWS(w, r)
		return
	}
	s.handleStatic(w, r)
}

func (s *Server) middleware(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		defer func() {
			if rec := recover(); rec != nil {
				log.Printf("[http] panic: %v (%s %s)", rec, r.Method, r.URL.Path)
				// 若尚未写响应，尝试返回 500；已写则只能中断
				writeErr(w, http.StatusInternalServerError, proto.ErrInternal, "服务端内部错误")
			}
		}()
		hdr := w.Header()
		hdr.Set("X-Content-Type-Options", "nosniff")
		hdr.Set("X-Frame-Options", "DENY")
		hdr.Set("Referrer-Policy", "no-referrer")
		hdr.Set("Permissions-Policy", "camera=(), microphone=(), geolocation=()")
		if strings.HasPrefix(r.URL.Path, "/api/") {
			hdr.Set("Cache-Control", "no-store")
		}
		hdr.Set("Content-Security-Policy",
			"default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; "+
				"img-src 'self' data: blob:; media-src 'self' blob:; connect-src 'self' ws: wss:; "+
				"font-src 'self'; object-src 'none'; base-uri 'self'; frame-ancestors 'none'; form-action 'self'")
		next.ServeHTTP(w, r)
	})
}

// ---------------------------------------------------------------------------
// JSON 辅助
// ---------------------------------------------------------------------------

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func writeOK(w http.ResponseWriter, fields map[string]any) {
	m := map[string]any{"ok": true}
	for k, v := range fields {
		m[k] = v
	}
	writeJSON(w, http.StatusOK, m)
}

func writeErr(w http.ResponseWriter, status int, code, message string) {
	writeJSON(w, status, map[string]any{
		"ok":    false,
		"error": &proto.ErrorInfo{Code: code, Message: message},
	})
}

func writeAuthErr(w http.ResponseWriter, status int, e *auth.Error) {
	body := map[string]any{
		"ok":    false,
		"error": &proto.ErrorInfo{Code: e.Code, Message: e.Message},
	}
	if e.RetryAfterSec > 0 {
		body["retryAfterSeconds"] = e.RetryAfterSec
		w.Header().Set("Retry-After", itoa(e.RetryAfterSec))
	}
	writeJSON(w, status, body)
}

func itoa(n int) string {
	if n <= 0 {
		return "0"
	}
	var buf [20]byte
	i := len(buf)
	for n > 0 {
		i--
		buf[i] = byte('0' + n%10)
		n /= 10
	}
	return string(buf[i:])
}

// ---------------------------------------------------------------------------
// 会话与 CSRF
// ---------------------------------------------------------------------------

func (s *Server) isHTTPS(r *http.Request) bool {
	if r.TLS != nil {
		return true
	}
	return s.Cfg.TrustProxy && strings.EqualFold(strings.TrimSpace(r.Header.Get("X-Forwarded-Proto")), "https")
}

func (s *Server) currentSession(r *http.Request) *store.Session {
	c, err := r.Cookie(cookieName)
	if err != nil || c.Value == "" {
		return nil
	}
	return s.Auth.ValidateSession(c.Value)
}

func (s *Server) setSessionCookie(w http.ResponseWriter, r *http.Request, id string, expires time.Time) {
	maxAge := int(time.Until(expires).Seconds())
	if maxAge < 1 {
		maxAge = 1
	}
	http.SetCookie(w, &http.Cookie{
		Name: cookieName, Value: id, Path: "/", Expires: expires, MaxAge: maxAge,
		HttpOnly: true, SameSite: http.SameSiteLaxMode, Secure: s.isHTTPS(r),
	})
}

func (s *Server) clearSessionCookie(w http.ResponseWriter, r *http.Request) {
	http.SetCookie(w, &http.Cookie{
		Name: cookieName, Value: "", Path: "/", MaxAge: -1, Expires: time.Unix(0, 0),
		HttpOnly: true, SameSite: http.SameSiteLaxMode, Secure: s.isHTTPS(r),
	})
}

// csrfOK 校验自定义请求头（跨站表单无法设置自定义头，配合 SameSite=Lax 防 CSRF）。
func csrfOK(r *http.Request) bool {
	return r.Header.Get(csrfHeaderName) == csrfHeaderValue
}

// originOK 若请求带 Origin 头，则要求与 Host（或信任代理时的 X-Forwarded-Host）一致。
func (s *Server) originOK(r *http.Request) bool {
	origin := r.Header.Get("Origin")
	if origin == "" {
		return true
	}
	u, err := parseOriginHost(origin)
	if err != nil {
		return false
	}
	if sameHostLoose(u, r.Host) {
		return true
	}
	if s.Cfg.TrustProxy {
		if xfh := r.Header.Get("X-Forwarded-Host"); xfh != "" {
			first := strings.TrimSpace(strings.Split(xfh, ",")[0])
			if sameHostLoose(u, first) {
				return true
			}
		}
	}
	return false
}

func parseOriginHost(origin string) (string, error) {
	idx := strings.Index(origin, "://")
	if idx < 0 {
		return "", errInvalidOrigin
	}
	rest := origin[idx+3:]
	if i := strings.IndexByte(rest, '/'); i >= 0 {
		rest = rest[:i]
	}
	if rest == "" {
		return "", errInvalidOrigin
	}
	return rest, nil
}

var errInvalidOrigin = &originError{}

type originError struct{}

func (*originError) Error() string { return "invalid origin" }

func sameHostLoose(a, b string) bool {
	if strings.EqualFold(a, b) {
		return true
	}
	if i := strings.LastIndexByte(a, ':'); i > 0 && !strings.Contains(a, "]") {
		a = a[:i]
	}
	if i := strings.LastIndexByte(b, ':'); i > 0 && !strings.Contains(b, "]") {
		b = b[:i]
	}
	return a != "" && strings.EqualFold(a, b)
}

// requireSession 返回当前会话；未登录时写 401 并返回 nil。
func (s *Server) requireSession(w http.ResponseWriter, r *http.Request) *store.Session {
	sess := s.currentSession(r)
	if sess == nil {
		writeErr(w, http.StatusUnauthorized, proto.ErrUnauthorized, "未登录或会话已过期，请重新登录")
		return nil
	}
	return sess
}

// requireMutating 校验登录 + CSRF + Origin（用于 POST 接口）。
func (s *Server) requireMutating(w http.ResponseWriter, r *http.Request) *store.Session {
	sess := s.requireSession(w, r)
	if sess == nil {
		return nil
	}
	if !csrfOK(r) || !s.originOK(r) {
		writeErr(w, http.StatusForbidden, "E_CSRF", "请求校验失败（缺少防跨站请求头或来源不匹配）")
		return nil
	}
	return sess
}

// ---------------------------------------------------------------------------
// 静态资源
// ---------------------------------------------------------------------------

var mimeByExt = map[string]string{
	".html": "text/html; charset=utf-8",
	".js":   "text/javascript; charset=utf-8",
	".mjs":  "text/javascript; charset=utf-8",
	".css":  "text/css; charset=utf-8",
	".json": "application/json; charset=utf-8",
	".svg":  "image/svg+xml",
	".png":  "image/png",
	".ico":  "image/x-icon",
	".map":  "application/json; charset=utf-8",
	".txt":  "text/plain; charset=utf-8",
}

func (s *Server) handleStatic(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	upath := path.Clean("/" + r.URL.Path)
	rel := strings.TrimPrefix(upath, "/")
	if rel == "" {
		rel = "index.html"
	}
	// 禁止访问隐藏文件或越级路径
	if strings.Contains(rel, "..") || strings.HasPrefix(path.Base(rel), ".") {
		http.NotFound(w, r)
		return
	}
	data, err := fs.ReadFile(s.webFS, rel)
	if err != nil {
		// SPA 回退：非静态资源路径一律返回 index.html（当前前端为 hash 路由，仅作兜底）
		if strings.HasPrefix(rel, "api/") || strings.HasPrefix(rel, "ws") {
			http.NotFound(w, r)
			return
		}
		data, err = fs.ReadFile(s.webFS, "index.html")
		if err != nil {
			http.Error(w, "index.html missing", http.StatusInternalServerError)
			return
		}
		rel = "index.html"
	}
	ext := strings.ToLower(path.Ext(rel))
	if ct, ok := mimeByExt[ext]; ok {
		w.Header().Set("Content-Type", ct)
	}
	w.Header().Set("Cache-Control", "no-cache")
	w.WriteHeader(http.StatusOK)
	if r.Method == http.MethodHead {
		return
	}
	_, _ = w.Write(data)
}
