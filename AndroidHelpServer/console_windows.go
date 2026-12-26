//go:build windows

package main

import "golang.org/x/sys/windows"

// 把 Windows 控制台代码页切到 UTF-8，保证启动横幅里的中文正常显示。
func init() {
	_ = windows.SetConsoleOutputCP(65001)
	_ = windows.SetConsoleCP(65001)
}
