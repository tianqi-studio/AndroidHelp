@echo off
chcp 65001 >nul
setlocal
cd /d "%~dp0"

echo ============================================================
echo   AndroidHelp Server - Windows 构建脚本
echo ============================================================
echo.

where go >nul 2>nul
if errorlevel 1 (
  echo [错误] 未找到 go 命令。请先安装 Go 1.23 或更高版本，并把 Go 的 bin 目录加入 PATH。
  echo        下载地址：https://go.dev/dl/
  pause
  exit /b 1
)

echo [1/3] 检查 Go 版本：
go version
echo.

echo [2/3] go mod tidy ...
go mod tidy
if errorlevel 1 (
  echo [错误] go mod tidy 失败（请检查网络 / GOPROXY 设置）。
  pause
  exit /b 1
)
echo.

echo [3/3] go build（Windows amd64，单文件 exe，无运行时依赖）...
set CGO_ENABLED=0
set GOOS=windows
set GOARCH=amd64
go build -trimpath -ldflags "-s -w" -o AndroidHelpServer.exe .
if errorlevel 1 (
  echo [错误] 编译失败。
  pause
  exit /b 1
)

echo.
echo 构建完成：%cd%\AndroidHelpServer.exe
echo 双击 AndroidHelpServer.exe 即可启动（首次运行会在窗口中打印一次性初始化码）。
echo.
pause
endlocal