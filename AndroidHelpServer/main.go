// AndroidHelp Server：Windows 服务端应用（单 exe + 内嵌 Web 控制台）。
package main

import (
	"context"
	"crypto/tls"
	"errors"
	"flag"
	"fmt"
	"net"
	"net/http"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"runtime"
	"strings"
	"syscall"
	"time"

	"androidhelp-server/internal/api"
	"androidhelp-server/internal/auth"
	"androidhelp-server/internal/config"
	"androidhelp-server/internal/hub"
	"androidhelp-server/internal/proto"
	"androidhelp-server/internal/store"
)

const version = "1.0.0"

func main() {
	var (
		flagConfig    string
		flagPort      int
		flagNoBrowser bool
		flagVersion   bool
	)
	flag.StringVar(&flagConfig, "config", "", "配置文件路径（默认：exe 同目录 config.json）")
	flag.IntVar(&flagPort, "port", 0, "覆盖监听端口（覆盖配置中的 listenAddr 端口）")
	flag.BoolVar(&flagNoBrowser, "no-browser", false, "启动后不自动打开浏览器")
	flag.BoolVar(&flagVersion, "version", false, "显示版本号并退出")
	flag.Parse()

	if flagVersion {
		fmt.Printf("AndroidHelpServer %s（协议版本 %d）\n", version, proto.ProtocolVersion)
		return
	}

	exeDir := config.ExecutableDir()
	cfgPath := flagConfig
	if strings.TrimSpace(cfgPath) == "" {
		cfgPath = config.DefaultConfigPath(exeDir)
	} else if abs, err := filepath.Abs(cfgPath); err == nil {
		cfgPath = abs
	}

	cfg, created, err := config.Load(cfgPath)
	if err != nil {
		fmt.Fprintf(os.Stderr, "[启动失败] %v\n", err)
		os.Exit(1)
	}
	if flagPort != 0 {
		if err := cfg.ApplyPortOverride(flagPort); err != nil {
			fmt.Fprintf(os.Stderr, "[启动失败] %v\n", err)
			os.Exit(1)
		}
	}
	if flagNoBrowser {
		cfg.AutoOpenBrowser = false
	}
	cfg.Normalize()

	dataDir, err := config.ResolveDataDir(exeDir, cfg.DataDir)
	if err != nil {
		fmt.Fprintf(os.Stderr, "[启动失败] %v\n请检查配置文件 %s 中的 dataDir，或确认 exe 所在目录 / 用户目录可写。\n", err, cfgPath)
		os.Exit(1)
	}
	dbPath := filepath.Join(dataDir, "androidhelp.db")

	st, err := store.Open(dbPath)
	if err != nil {
		fmt.Fprintf(os.Stderr, "[启动失败] 无法打开数据库 %s：%v\n", dbPath, err)
		os.Exit(1)
	}
	defer st.Close()

	authMgr, err := auth.New(st, cfg.SessionTTLDays)
	if err != nil {
		fmt.Fprintf(os.Stderr, "[启动失败] 初始化鉴权模块失败：%v\n", err)
		os.Exit(1)
	}
	h, err := hub.New(st, cfg, version, authMgr.CheckDeviceToken)
	if err != nil {
		fmt.Fprintf(os.Stderr, "[启动失败] 初始化设备中心失败：%v\n", err)
		os.Exit(1)
	}

	addrs := config.BuildAddresses(cfg.ListenAddr, cfg.TLSEnabled())
	srvAPI, err := api.New(h, authMgr, st, cfg, version, addrs, dataDir, cfgPath)
	if err != nil {
		fmt.Fprintf(os.Stderr, "[启动失败] 初始化 HTTP 服务失败：%v\n", err)
		os.Exit(1)
	}

	// 定期清理过期会话与旧日志
	st.Prune(time.Now())
	stopPrune := make(chan struct{})
	go func() {
		t := time.NewTicker(6 * time.Hour)
		defer t.Stop()
		for {
			select {
			case <-t.C:
				st.Prune(time.Now())
			case <-stopPrune:
				return
			}
		}
	}()

	httpSrv := &http.Server{
		Addr:              cfg.ListenAddr,
		Handler:           srvAPI.Handler(),
		ReadHeaderTimeout: 15 * time.Second,
		IdleTimeout:       120 * time.Second,
		MaxHeaderBytes:    1 << 20,
		// 不设置 ReadTimeout / WriteTimeout：大文件上传下载与 WebSocket 长连接不受超时打断
	}

	ln, err := net.Listen("tcp", cfg.ListenAddr)
	if err != nil {
		fmt.Fprintf(os.Stderr, "\n[启动失败] 无法监听 %s：%v\n", cfg.ListenAddr, err)
		fmt.Fprintf(os.Stderr, "端口可能已被其他程序占用。请关闭占用程序，或：\n")
		fmt.Fprintf(os.Stderr, "  1) 使用参数指定其它端口：AndroidHelpServer.exe -port 8081\n")
		fmt.Fprintf(os.Stderr, "  2) 修改配置文件 %s 中的 listenAddr\n\n", cfgPath)
		os.Exit(1)
	}

	var tlsEnabled bool
	if cfg.TLSEnabled() {
		cert, err := tls.LoadX509KeyPair(cfg.TLSCertFile, cfg.TLSKeyFile)
		if err != nil {
			fmt.Fprintf(os.Stderr, "[启动失败] 加载 TLS 证书/私钥失败：%v\n（tlsCertFile=%s，tlsKeyFile=%s）\n", err, cfg.TLSCertFile, cfg.TLSKeyFile)
			os.Exit(1)
		}
		httpSrv.TLSConfig = &tls.Config{Certificates: []tls.Certificate{cert}, MinVersion: tls.VersionTLS12}
		tlsEnabled = true
	}

	printBanner(cfg, cfgPath, dataDir, dbPath, addrs, created, tlsEnabled, authMgr)

	serveErr := make(chan error, 1)
	go func() {
		var err error
		if tlsEnabled {
			err = httpSrv.ServeTLS(ln, "", "")
		} else {
			err = httpSrv.Serve(ln)
		}
		if err != nil && !errors.Is(err, http.ErrServerClosed) {
			serveErr <- err
		}
	}()

	if cfg.AutoOpenBrowser && len(addrs.ConsoleURLs) > 0 {
		url := addrs.ConsoleURLs[0]
		go func() {
			time.Sleep(600 * time.Millisecond)
			openBrowser(url)
		}()
	}

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, os.Interrupt, syscall.SIGTERM)

	select {
	case <-sigCh:
		fmt.Println("\n正在关闭服务端…")
	case err := <-serveErr:
		fmt.Fprintf(os.Stderr, "\n[运行错误] HTTP 服务异常退出：%v\n", err)
	}

	close(stopPrune)
	h.Shutdown()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	_ = httpSrv.Shutdown(ctx)
	_ = st.Close()
	fmt.Println("已安全退出。")
}

func printBanner(cfg *config.Config, cfgPath, dataDir, dbPath string, addrs config.AddressInfo, cfgCreated, tlsEnabled bool, authMgr *auth.Manager) {
	line := strings.Repeat("=", 64)
	sep := strings.Repeat("-", 64)
	fmt.Println()
	fmt.Println(line)
	fmt.Printf("  AndroidHelp Server v%s（协议版本 %d）\n", version, proto.ProtocolVersion)
	fmt.Println(sep)
	fmt.Printf("  数据目录 : %s\n", dataDir)
	fmt.Printf("  配置文件 : %s%s\n", cfgPath, map[bool]string{true: "（首次运行已自动生成默认配置）", false: ""}[cfgCreated])
	fmt.Printf("  数据库   : %s\n", dbPath)
	fmt.Printf("  TLS      : %s\n", map[bool]string{true: "已启用（内置 HTTPS）", false: "未启用（HTTP，可由 frp / 反向代理终结 TLS）"}[tlsEnabled])
	fmt.Println(sep)
	fmt.Println("  控制台访问地址（用 Chrome / Edge 打开）:")
	for _, u := range addrs.ConsoleURLs {
		fmt.Printf("    %s\n", u)
	}
	fmt.Println("  设备接入地址（手机 App「设置 → 服务器地址」填写）:")
	for _, u := range addrs.DeviceWSURL {
		fmt.Printf("    %s\n", u)
	}
	if !tlsEnabled {
		fmt.Println("    提示：局域网使用 ws:// 时，需在手机 App 设置中打开「允许明文 ws（仅局域网/调试）」；")
		fmt.Println("          公网请通过 frp HTTPS 转发并使用 wss://你的域名/ws。")
	}
	fmt.Println("  设备接入 Token：请在控制台「设置」页查看 / 复制（请勿泄露给他人）。")
	fmt.Println(sep)
	if !authMgr.IsInitialized() {
		fmt.Println("  【首次使用 · 一次性初始化码】")
		fmt.Println()
		fmt.Printf("        初始化码：  %s\n", authMgr.InitCode())
		fmt.Println()
		fmt.Println("  请在浏览器打开控制台后输入上面的初始化码，并设置管理员密码（至少 8 位）。")
		fmt.Println("  初始化完成后该初始化码立即失效，且不会再次显示。")
		fmt.Println(sep)
	} else {
		fmt.Println("  已初始化：请在浏览器打开控制台，输入管理员密码登录。")
		fmt.Println(sep)
	}
	fmt.Println("  按 Ctrl+C 退出服务端（会安全关闭监听与数据库）。")
	fmt.Println(line)
	fmt.Println()
}

func openBrowser(u string) {
	var cmd *exec.Cmd
	switch runtime.GOOS {
	case "windows":
		cmd = exec.Command("rundll32", "url.dll,FileProtocolHandler", u)
	case "darwin":
		cmd = exec.Command("open", u)
	default:
		cmd = exec.Command("xdg-open", u)
	}
	if err := cmd.Start(); err != nil {
		if runtime.GOOS == "windows" {
			_ = exec.Command("cmd", "/c", "start", "", u).Start()
		}
	}
}
