package com.androidhelp.connection

import com.androidhelp.protocol.Protocol
import java.net.URI

class EndpointException(message: String) : Exception(message)

/**
 * 服务器地址规范化。
 *
 * 规则：
 *  - 用户只填 `host:port` 时自动补全为 `wss://host:port/`（根路径 `/`）；
 *  - 支持完整 URL（`wss://host:port/path`、`ws://host:port/path`），保留其路径与查询参数；
 *  - 路径为空或 `/` 时保持根路径 `/`（不再自动补全 `/ws`）；
 *  - 只接受 ws / wss；明文 ws 需要显式开启「允许明文 ws」开关，默认只允许 wss。
 */
object ServerEndpoint {
    data class Endpoint(
        val wsUrl: String,
        val scheme: String,
        val host: String,
        val port: Int,
        val path: String,
    ) {
        val isInsecure: Boolean get() = scheme == "ws"
    }

    fun normalize(rawInput: String, allowInsecureWs: Boolean): Endpoint {
        val input = rawInput.trim()
        if (input.isEmpty()) throw EndpointException("服务器地址不能为空")
        if (input.any { it.isWhitespace() }) throw EndpointException("服务器地址不能包含空白字符")

        val withScheme = if (input.contains("://")) input else "wss://$input"

        val uri: URI = try {
            URI(withScheme)
        } catch (e: Exception) {
            throw EndpointException("服务器地址格式不正确：${e.message ?: "无法解析"}")
        }

        val scheme = uri.scheme?.lowercase() ?: throw EndpointException("服务器地址缺少协议（wss://）")
        if (scheme != "ws" && scheme != "wss") {
            throw EndpointException("不支持的协议「$scheme」，只支持 wss://（或显式开启后使用 ws://）")
        }
        if (uri.userInfo != null) throw EndpointException("服务器地址中不要包含用户名密码，鉴权请使用 Token")
        val host = uri.host ?: throw EndpointException("服务器地址缺少主机名，例如 wss://example.com:8443/")
        if (host.isBlank()) throw EndpointException("服务器地址缺少主机名")
        val port = when {
            uri.port != -1 -> uri.port
            scheme == "wss" -> 443
            else -> 80
        }
        if (port !in 1..65535) throw EndpointException("端口号超出范围：$port")

        var path = uri.rawPath ?: ""
        if (path.isEmpty() || path == "/") path = Protocol.DEFAULT_WS_PATH
        if (!path.startsWith("/")) path = "/$path"

        var query = uri.rawQuery
        if (query.isNullOrEmpty()) query = null

        if (scheme == "ws" && !allowInsecureWs) {
            throw EndpointException("默认只允许加密的 wss:// 连接。如仅在局域网/调试使用明文 ws，请先在「设置」中开启「允许明文 ws」")
        }

        val hostPart = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        val defaultPort = if (scheme == "wss") 443 else 80
        val portPart = if (port == defaultPort) "" else ":$port"
        val queryPart = if (query != null) "?$query" else ""
        val url = "$scheme://$hostPart$portPart$path$queryPart"
        return Endpoint(url, scheme, host, port, path)
    }
}