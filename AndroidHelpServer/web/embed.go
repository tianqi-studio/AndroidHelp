// Package web 把控制台前端静态资源（HTML / CSS / JS / 本地 vendor 库）嵌入二进制。
package web

import "embed"

//go:embed index.html css js vendor
var FS embed.FS
