// Package auth 负责管理员密码（bcrypt）、首次初始化码、登录会话与登录限速。
package auth

import (
	"crypto/rand"
	"crypto/subtle"
	"encoding/base64"
	"errors"
	"math"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"golang.org/x/crypto/bcrypt"

	"androidhelp-server/internal/store"
)

const (
	kvPasswordHash   = "admin_password_hash"
	kvInitializedAt  = "initialized_at"
	kvDeviceToken    = "device_token"
	kvSessionTTLDays = "session_ttl_days"

	// MinPasswordLen 管理员密码最短长度（按字符计）。
	MinPasswordLen = 8
	// MaxPasswordBytes bcrypt 只处理前 72 字节。
	MaxPasswordBytes = 72
)

// Error 带错误码的鉴权错误（api 层转换为响应）。
type Error struct {
	Code          string
	Message       string
	RetryAfterSec int
}

func (e *Error) Error() string { return e.Message }

var (
	ErrAlreadyInitialized = &Error{Code: "E_ALREADY_INITIALIZED", Message: "服务端已完成初始化"}
	ErrNotInitialized     = &Error{Code: "E_NOT_INITIALIZED", Message: "服务端尚未初始化，请先使用初始化码设置管理员密码"}
	ErrBadInitCode        = &Error{Code: "E_BAD_INIT_CODE", Message: "初始化码不正确"}
	ErrBadCredentials     = &Error{Code: "E_BAD_CREDENTIALS", Message: "密码不正确"}
)

func weakPassword(msg string) *Error {
	return &Error{Code: "E_WEAK_PASSWORD", Message: msg}
}

// Manager 管理密码、初始化码、会话与限速。
type Manager struct {
	st *store.Store

	mu             sync.Mutex
	initCode       string // 仅内存保存；初始化完成后清空
	pwHash         []byte
	initialized    bool
	sessionTTLDays int
	limiter        *limiter
}

// New 创建 Manager；若尚未初始化则生成一次性初始化码（供启动窗口打印）。
func New(st *store.Store, sessionTTLDays int) (*Manager, error) {
	if sessionTTLDays < 1 {
		sessionTTLDays = 7
	}
	if sessionTTLDays > 30 {
		sessionTTLDays = 30
	}
	m := &Manager{st: st, sessionTTLDays: sessionTTLDays, limiter: newLimiter()}

	if v, ok, err := st.GetKV(kvSessionTTLDays); err == nil && ok {
		var d int
		if _, err := fmtSscan(v, &d); err == nil && d >= 1 && d <= 30 {
			m.sessionTTLDays = d
		}
	}
	hash, ok, err := st.GetKV(kvPasswordHash)
	if err != nil {
		return nil, err
	}
	if ok && hash != "" {
		m.pwHash = []byte(hash)
		m.initialized = true
	} else {
		m.initCode = generateInitCode()
	}
	// 确保设备接入 Token 已生成并持久化
	if _, ok, err := st.GetKV(kvDeviceToken); err != nil {
		return nil, err
	} else if !ok {
		if err := st.SetKV(kvDeviceToken, randomToken(32)); err != nil {
			return nil, err
		}
	}
	return m, nil
}

func fmtSscan(s string, out *int) (int, error) {
	n := 0
	for _, c := range strings.TrimSpace(s) {
		if c < '0' || c > '9' {
			return 0, errors.New("not number")
		}
		n = n*10 + int(c-'0')
		if n > 1000000 {
			return 0, errors.New("overflow")
		}
	}
	if len(strings.TrimSpace(s)) == 0 {
		return 0, errors.New("empty")
	}
	*out = n
	return 1, nil
}

func randomToken(nBytes int) string {
	b := make([]byte, nBytes)
	if _, err := rand.Read(b); err != nil {
		// 极端情况下 crypto/rand 不可用：直接 panic，避免生成弱随机 Token
		panic("crypto/rand 不可用: " + err.Error())
	}
	return base64.RawURLEncoding.EncodeToString(b)
}

func newSessionID() string { return randomToken(32) }

const initCodeAlphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

func generateInitCode() string {
	b := make([]byte, 8)
	randBytes := make([]byte, 8)
	if _, err := rand.Read(randBytes); err != nil {
		panic("crypto/rand 不可用: " + err.Error())
	}
	for i := range b {
		b[i] = initCodeAlphabet[int(randBytes[i])%len(initCodeAlphabet)]
	}
	return string(b[0:4]) + "-" + string(b[4:8])
}

// InitCode 返回当前一次性初始化码（已初始化时为空串）。
func (m *Manager) InitCode() string {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.initCode
}

// IsInitialized 是否已设置管理员密码。
func (m *Manager) IsInitialized() bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.initialized
}

// SessionTTLDays 当前会话有效期（天）。
func (m *Manager) SessionTTLDays() int {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.sessionTTLDays
}

// SetSessionTTLDays 修改会话有效期（1~30 天，持久化）。
func (m *Manager) SetSessionTTLDays(days int) error {
	if days < 1 || days > 30 {
		return &Error{Code: "E_BAD_REQUEST", Message: "会话有效期必须在 1~30 天之间"}
	}
	m.mu.Lock()
	m.sessionTTLDays = days
	m.mu.Unlock()
	return m.st.SetKV(kvSessionTTLDays, itoa(days))
}

func itoa(n int) string {
	if n == 0 {
		return "0"
	}
	neg := n < 0
	if neg {
		n = -n
	}
	var buf [20]byte
	i := len(buf)
	for n > 0 {
		i--
		buf[i] = byte('0' + n%10)
		n /= 10
	}
	if neg {
		i--
		buf[i] = '-'
	}
	return string(buf[i:])
}

func normalizeInitCode(s string) string {
	s = strings.ToUpper(strings.TrimSpace(s))
	s = strings.ReplaceAll(s, "-", "")
	s = strings.ReplaceAll(s, " ", "")
	return s
}

func validatePassword(pw string) error {
	if utf8.RuneCountInString(pw) < MinPasswordLen {
		return weakPassword("密码至少需要 8 位")
	}
	if len(pw) > MaxPasswordBytes {
		return weakPassword("密码过长（不能超过 72 字节）")
	}
	return nil
}

// Init 使用初始化码设置管理员密码，并创建一个已登录会话。
func (m *Manager) Init(code, password, ip string) (string, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.initialized {
		return "", ErrAlreadyInitialized
	}
	want := normalizeInitCode(m.initCode)
	got := normalizeInitCode(code)
	if len(want) == 0 || subtle.ConstantTimeCompare([]byte(want), []byte(got)) != 1 {
		return "", ErrBadInitCode
	}
	if err := validatePassword(password); err != nil {
		return "", err
	}
	hash, err := bcrypt.GenerateFromPassword([]byte(password), bcrypt.DefaultCost)
	if err != nil {
		return "", &Error{Code: "E_INTERNAL", Message: "生成密码哈希失败"}
	}
	if err := m.st.SetKV(kvPasswordHash, string(hash)); err != nil {
		return "", &Error{Code: "E_INTERNAL", Message: "保存密码失败"}
	}
	_ = m.st.SetKV(kvInitializedAt, time.Now().Format(time.RFC3339))
	m.pwHash = hash
	m.initialized = true
	m.initCode = ""
	return m.createSessionLocked(ip)
}

// Login 校验管理员密码；失败时计入限速并返回错误。
func (m *Manager) Login(password, ip string) (string, error) {
	if !m.IsInitialized() {
		return "", ErrNotInitialized
	}
	if ok, retry := m.limiter.Allow(ip); !ok {
		return "", &Error{Code: "E_RATE_LIMITED", Message: "登录失败次数过多，请稍后再试", RetryAfterSec: retry}
	}
	m.mu.Lock()
	hash := append([]byte(nil), m.pwHash...)
	m.mu.Unlock()
	if err := bcrypt.CompareHashAndPassword(hash, []byte(password)); err != nil {
		m.limiter.Fail(ip)
		if ok, retry := m.limiter.Allow(ip); !ok {
			return "", &Error{Code: "E_RATE_LIMITED", Message: "登录失败次数过多，请稍后再试", RetryAfterSec: retry}
		}
		return "", ErrBadCredentials
	}
	m.limiter.Success(ip)
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.createSessionLocked(ip)
}

func (m *Manager) createSessionLocked(ip string) (string, error) {
	now := time.Now()
	id := newSessionID()
	exp := now.Add(time.Duration(m.sessionTTLDays) * 24 * time.Hour)
	err := m.st.CreateSession(store.Session{
		ID: id, CreatedAt: now.UnixMilli(), ExpiresAt: exp.UnixMilli(), LastSeenAt: now.UnixMilli(), IP: ip,
	})
	if err != nil {
		return "", &Error{Code: "E_INTERNAL", Message: "创建会话失败"}
	}
	go func() {
		_ = m.st.DeleteExpiredSessions(time.Now().UnixMilli())
	}()
	return id, nil
}

// ValidateSession 校验会话 cookie 值是否有效；无效/过期返回 nil。
func (m *Manager) ValidateSession(id string) *store.Session {
	if id == "" {
		return nil
	}
	sess, err := m.st.GetSession(id)
	if err != nil || sess == nil {
		return nil
	}
	now := time.Now().UnixMilli()
	if sess.ExpiresAt <= now {
		_ = m.st.DeleteSession(id)
		return nil
	}
	if now-sess.LastSeenAt > 60_000 {
		_ = m.st.TouchSession(id, now)
		sess.LastSeenAt = now
	}
	return sess
}

// Logout 作废会话。
func (m *Manager) Logout(id string) {
	if id != "" {
		_ = m.st.DeleteSession(id)
	}
}

// ChangePassword 校验旧密码并修改密码，同时使其它会话失效（保留 keepSessionID）。
func (m *Manager) ChangePassword(oldPassword, newPassword, keepSessionID string) error {
	if !m.IsInitialized() {
		return ErrNotInitialized
	}
	m.mu.Lock()
	hash := append([]byte(nil), m.pwHash...)
	m.mu.Unlock()
	if err := bcrypt.CompareHashAndPassword(hash, []byte(oldPassword)); err != nil {
		return &Error{Code: "E_BAD_CREDENTIALS", Message: "当前密码不正确"}
	}
	if err := validatePassword(newPassword); err != nil {
		return err
	}
	newHash, err := bcrypt.GenerateFromPassword([]byte(newPassword), bcrypt.DefaultCost)
	if err != nil {
		return &Error{Code: "E_INTERNAL", Message: "生成密码哈希失败"}
	}
	if err := m.st.SetKV(kvPasswordHash, string(newHash)); err != nil {
		return &Error{Code: "E_INTERNAL", Message: "保存密码失败"}
	}
	m.mu.Lock()
	m.pwHash = newHash
	m.mu.Unlock()
	_ = m.st.DeleteOtherSessions(keepSessionID)
	return nil
}

// DeviceToken 返回当前设备接入 Token。
func (m *Manager) DeviceToken() string {
	v, _, _ := m.st.GetKV(kvDeviceToken)
	return v
}

// RegenerateDeviceToken 重新生成设备接入 Token（旧 Token 立即失效）。
func (m *Manager) RegenerateDeviceToken() (string, error) {
	token := randomToken(32)
	if err := m.st.SetKV(kvDeviceToken, token); err != nil {
		return "", err
	}
	return token, nil
}

// CheckDeviceToken 常量时间比较设备 Token。
func (m *Manager) CheckDeviceToken(token string) bool {
	if token == "" {
		return false
	}
	want := m.DeviceToken()
	if want == "" {
		return false
	}
	return subtle.ConstantTimeCompare([]byte(want), []byte(token)) == 1
}

// ---------------------------------------------------------------------------
// 登录限速
// ---------------------------------------------------------------------------

type limitEntry struct {
	fails       int
	lockedUntil time.Time
	last        time.Time
}

type limiter struct {
	mu sync.Mutex
	m  map[string]*limitEntry
}

func newLimiter() *limiter { return &limiter{m: map[string]*limitEntry{}} }

// Allow 返回该 IP 当前是否允许尝试登录；不允许时给出剩余等待秒数。
func (l *limiter) Allow(ip string) (bool, int) {
	l.mu.Lock()
	defer l.mu.Unlock()
	now := time.Now()
	if len(l.m) > 4096 {
		for k, v := range l.m {
			if now.Sub(v.last) > time.Hour && now.After(v.lockedUntil) {
				delete(l.m, k)
			}
		}
	}
	e, ok := l.m[ip]
	if !ok {
		return true, 0
	}
	if now.Before(e.lockedUntil) {
		sec := int(math.Ceil(e.lockedUntil.Sub(now).Seconds()))
		if sec < 1 {
			sec = 1
		}
		return false, sec
	}
	return true, 0
}

// Fail 记录一次失败；连续失败达到 5 次后锁定，锁定时间随失败次数翻倍（60s 起，上限 900s）。
func (l *limiter) Fail(ip string) {
	l.mu.Lock()
	defer l.mu.Unlock()
	now := time.Now()
	e, ok := l.m[ip]
	if !ok {
		e = &limitEntry{}
		l.m[ip] = e
	}
	e.fails++
	e.last = now
	if e.fails >= 5 {
		lock := time.Duration(60<<uint(e.fails-5)) * time.Second
		if lock > 15*time.Minute || lock <= 0 {
			lock = 15 * time.Minute
		}
		e.lockedUntil = now.Add(lock)
	}
}

// Success 登录成功后清除该 IP 的失败记录。
func (l *limiter) Success(ip string) {
	l.mu.Lock()
	defer l.mu.Unlock()
	delete(l.m, ip)
}
