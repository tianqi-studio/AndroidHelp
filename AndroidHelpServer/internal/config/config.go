// Package config 负责服务端配置加载、数据目录解析与访问地址计算。
package config

import (
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
)

// Config 是 config.json 的结构。
type Config struct {
	// ListenAddr HTTP(S) 监听地址。默认 0.0.0.0:8080；改为 127.0.0.1:8080 则只允许本机 frpc 转发访问。
	ListenAddr string `json:"listenAddr"`
	// DataDir 数据目录（SQLite、日志等）。留空则自动：exe 同目录 data/，不可写时回退到用户目录。
	DataDir string `json:"dataDir"`
	// SessionTTLDays 控制台登录会话有效期（天），1~30，默认 7。
	SessionTTLDays int `json:"sessionTtlDays"`
	// AutoOpenBrowser 启动后自动打开系统默认浏览器访问控制台。
	AutoOpenBrowser bool `json:"autoOpenBrowser"`
	// TLSCertFile / TLSKeyFile 可选：都填写则直接以 HTTPS 监听（不填为 HTTP，由 frp / 反代终结 TLS）。
	TLSCertFile string `json:"tlsCertFile"`
	TLSKeyFile  string `json:"tlsKeyFile"`
	// TrustProxy 是否信任反向代理请求头（X-Forwarded-For / X-Forwarded-Proto / X-Forwarded-Host）。默认 false。
	TrustProxy bool `json:"trustProxy"`
	// HeartbeatIntervalSec 在 hello.ack 中下发给客户端的心跳间隔（秒），5~120，默认 20。
	HeartbeatIntervalSec int `json:"heartbeatIntervalSec"`
	// MaxUploadMB 单次上传（文件 / APK）的最大大小（MB），默认 4096。
	MaxUploadMB int `json:"maxUploadMB"`
}

// Default 返回默认配置。
func Default() *Config {
	return &Config{
		ListenAddr:           "0.0.0.0:8080",
		DataDir:              "",
		SessionTTLDays:       7,
		AutoOpenBrowser:      true,
		TLSCertFile:          "",
		TLSKeyFile:           "",
		TrustProxy:           false,
		HeartbeatIntervalSec: 20,
		MaxUploadMB:          4096,
	}
}

// Normalize 修正越界/缺失字段为安全默认值。
func (c *Config) Normalize() {
	d := Default()
	if strings.TrimSpace(c.ListenAddr) == "" {
		c.ListenAddr = d.ListenAddr
	}
	if c.SessionTTLDays == 0 {
		c.SessionTTLDays = d.SessionTTLDays
	}
	if c.SessionTTLDays < 1 {
		c.SessionTTLDays = 1
	}
	if c.SessionTTLDays > 30 {
		c.SessionTTLDays = 30
	}
	if c.HeartbeatIntervalSec == 0 {
		c.HeartbeatIntervalSec = d.HeartbeatIntervalSec
	}
	if c.HeartbeatIntervalSec < 5 {
		c.HeartbeatIntervalSec = 5
	}
	if c.HeartbeatIntervalSec > 120 {
		c.HeartbeatIntervalSec = 120
	}
	if c.MaxUploadMB == 0 {
		c.MaxUploadMB = d.MaxUploadMB
	}
	if c.MaxUploadMB < 1 {
		c.MaxUploadMB = 1
	}
	if c.MaxUploadMB > 65536 {
		c.MaxUploadMB = 65536
	}
}

// TLSEnabled 是否启用内置 HTTPS。
func (c *Config) TLSEnabled() bool {
	return strings.TrimSpace(c.TLSCertFile) != "" && strings.TrimSpace(c.TLSKeyFile) != ""
}

// Port 返回监听端口。
func (c *Config) Port() int {
	_, p, err := net.SplitHostPort(c.ListenAddr)
	if err != nil {
		return 8080
	}
	n, err := strconv.Atoi(p)
	if err != nil || n <= 0 || n > 65535 {
		return 8080
	}
	return n
}

// ExecutableDir 返回 exe 所在目录（失败时退回当前工作目录）。
func ExecutableDir() string {
	exe, err := os.Executable()
	if err == nil {
		if real, err2 := filepath.EvalSymlinks(exe); err2 == nil {
			exe = real
		}
		return filepath.Dir(exe)
	}
	wd, _ := os.Getwd()
	return wd
}

// DirWritable 测试目录是否可写（目录不存在时尝试创建）。
func DirWritable(dir string) bool {
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return false
	}
	f, err := os.CreateTemp(dir, ".ah_write_test_*")
	if err != nil {
		return false
	}
	name := f.Name()
	_ = f.Close()
	_ = os.Remove(name)
	return true
}

// FallbackBaseDir 返回 exe 目录不可写时的用户级回退根目录。
func FallbackBaseDir() string {
	if runtime.GOOS == "windows" {
		if la := os.Getenv("LOCALAPPDATA"); la != "" {
			return filepath.Join(la, "AndroidHelpServer")
		}
		if up := os.Getenv("USERPROFILE"); up != "" {
			return filepath.Join(up, "AppData", "Local", "AndroidHelpServer")
		}
	}
	if dir, err := os.UserConfigDir(); err == nil && dir != "" {
		return filepath.Join(dir, "AndroidHelpServer")
	}
	if home, err := os.UserHomeDir(); err == nil && home != "" {
		return filepath.Join(home, ".androidhelp-server")
	}
	return filepath.Join(os.TempDir(), "AndroidHelpServer")
}

// DefaultConfigPath 返回未指定 -config 时的配置文件路径：
// exe 同目录可写用 exeDir/config.json，否则用回退目录下的 config.json。
func DefaultConfigPath(exeDir string) string {
	candidate := filepath.Join(exeDir, "config.json")
	if _, err := os.Stat(candidate); err == nil {
		return candidate
	}
	if DirWritable(exeDir) {
		return candidate
	}
	return filepath.Join(FallbackBaseDir(), "config.json")
}

// Load 读取配置文件；不存在时写入默认配置。
func Load(path string) (cfg *Config, created bool, err error) {
	raw, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		cfg = Default()
		if err := save(path, cfg); err != nil {
			return nil, false, fmt.Errorf("写入默认配置失败: %w", err)
		}
		return cfg, true, nil
	}
	if err != nil {
		return nil, false, fmt.Errorf("读取配置文件失败: %w", err)
	}
	cfg = Default()
	// 先填默认值再反序列化，缺失字段保持默认
	if err := json.Unmarshal(raw, cfg); err != nil {
		return nil, false, fmt.Errorf("解析配置文件 %s 失败: %w", path, err)
	}
	cfg.Normalize()
	return cfg, false, nil
}

func save(path string, cfg *Config) error {
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return err
	}
	b, err := json.MarshalIndent(cfg, "", "  ")
	if err != nil {
		return err
	}
	b = append(b, '\n')
	return os.WriteFile(path, b, 0o600)
}

// ApplyPortOverride 用 -port 覆盖监听端口（保留原监听主机）。
func (c *Config) ApplyPortOverride(port int) error {
	if port <= 0 || port > 65535 {
		return fmt.Errorf("无效端口: %d", port)
	}
	host, _, err := net.SplitHostPort(c.ListenAddr)
	if err != nil {
		host = "0.0.0.0"
	}
	c.ListenAddr = net.JoinHostPort(host, strconv.Itoa(port))
	return nil
}

// ResolveDataDir 解析实际使用的数据目录。
func ResolveDataDir(exeDir, cfgDataDir string) (string, error) {
	if strings.TrimSpace(cfgDataDir) != "" {
		dir := cfgDataDir
		if !filepath.IsAbs(dir) {
			dir = filepath.Join(exeDir, dir)
		}
		dir = filepath.Clean(dir)
		if !DirWritable(dir) {
			return "", fmt.Errorf("配置的数据目录不可写: %s", dir)
		}
		return dir, nil
	}
	exeData := filepath.Join(exeDir, "data")
	if DirWritable(exeData) {
		return exeData, nil
	}
	fallback := FallbackBaseDir()
	if DirWritable(fallback) {
		return fallback, nil
	}
	return "", fmt.Errorf("数据目录不可写: %s 与 %s", exeData, fallback)
}

// LocalIPv4s 返回本机非回环 IPv4 地址。
func LocalIPv4s() []string {
	var out []string
	ifaces, err := net.Interfaces()
	if err != nil {
		return out
	}
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		for _, a := range addrs {
			var ip net.IP
			switch v := a.(type) {
			case *net.IPNet:
				ip = v.IP
			case *net.IPAddr:
				ip = v.IP
			}
			if ip == nil || ip.IsLoopback() {
				continue
			}
			if v4 := ip.To4(); v4 != nil {
				out = append(out, v4.String())
			}
		}
	}
	return out
}

// AddressInfo 描述控制台访问地址与设备接入地址。
type AddressInfo struct {
	ConsoleURLs []string `json:"consoleUrls"`
	DeviceWSURL []string `json:"deviceWsUrls"`
}

// BuildAddresses 根据监听地址与 TLS 开关计算访问地址：
//   - ConsoleURLs：控制台访问地址（本机 localhost + 局域网 IP，或配置中的监听主机）；
//   - DeviceWSURL：设备接入地址固定为本机回环地址 + 根路径，默认即 ws://127.0.0.1:8080/（启用 TLS 时为 wss://）。
func BuildAddresses(listenAddr string, tlsEnabled bool) AddressInfo {
	scheme := "http"
	wsScheme := "ws"
	if tlsEnabled {
		scheme = "https"
		wsScheme = "wss"
	}
	host, port, err := net.SplitHostPort(listenAddr)
	if err != nil {
		host, port = "0.0.0.0", "8080"
	}
	var hosts []string
	if host == "" || host == "0.0.0.0" || host == "::" || host == "[::]" {
		hosts = append(hosts, "localhost")
		hosts = append(hosts, LocalIPv4s()...)
	} else {
		hosts = append(hosts, host)
	}
	info := AddressInfo{ConsoleURLs: []string{}, DeviceWSURL: []string{}}
	seen := map[string]bool{}
	for _, h := range hosts {
		if seen[h] {
			continue
		}
		seen[h] = true
		info.ConsoleURLs = append(info.ConsoleURLs, fmt.Sprintf("%s://%s", scheme, net.JoinHostPort(h, port)))
	}
	// 设备接入地址统一使用本机回环地址 + 根路径，如 ws://127.0.0.1:8080/
	info.DeviceWSURL = append(info.DeviceWSURL, fmt.Sprintf("%s://%s/", wsScheme, net.JoinHostPort("127.0.0.1", port)))
	return info
}
