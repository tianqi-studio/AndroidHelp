package com.androidhelp.ui.screens

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.androidhelp.connection.ConnectionState
import com.androidhelp.connection.EndpointException
import com.androidhelp.connection.ServerEndpoint
import com.androidhelp.data.AppSettings
import com.androidhelp.privilege.PrivilegeMode
import com.androidhelp.privilege.PrivilegeState
import com.androidhelp.screen.ScreenSessionManager
import com.androidhelp.ui.MainViewModel
import com.androidhelp.ui.StatusColors
import com.androidhelp.ui.components.InfoRow
import com.androidhelp.ui.components.SectionCard
import com.androidhelp.ui.components.StatusDot

@Composable
fun HomeScreen(viewModel: MainViewModel) {
    val connection by viewModel.connectionState.collectAsStateWithLifecycle()
    val privilege by viewModel.privilegeState.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val terminalCount by viewModel.terminalCount.collectAsStateWithLifecycle()
    val screenState by viewModel.screenState.collectAsStateWithLifecycle()
    val screenCount by viewModel.screenCount.collectAsStateWithLifecycle()

    val dark = isSystemInDarkTheme()
    val okColor = if (dark) StatusColors.okDark else StatusColors.ok
    val warnColor = if (dark) StatusColors.warnDark else StatusColors.warn
    val errColor = if (dark) StatusColors.errDark else StatusColors.err
    val idleColor = if (dark) StatusColors.idleDark else StatusColors.idle

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("AndroidHelp", style = MaterialTheme.typography.headlineSmall)
        Text(
            "远程设备管理 · 被控端（只主动出站连接服务器，不监听任何端口）",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        SectionCard(title = "连接状态") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusDot(
                    color = when (connection) {
                        is ConnectionState.Connecting, is ConnectionState.Reconnecting -> warnColor
                        is ConnectionState.Connected -> okColor
                        is ConnectionState.Failed -> errColor
                        ConnectionState.Disconnected -> idleColor
                    }
                )
                Text(connection.title, style = MaterialTheme.typography.titleMedium)
                if (connection is ConnectionState.Connecting || connection is ConnectionState.Reconnecting) {
                    Spacer(Modifier.size(4.dp))
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                }
            }
            Text(
                text = connection.detail,
                style = MaterialTheme.typography.bodySmall,
                color = if (connection is ConnectionState.Failed) errColor else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            InfoRow("服务器", normalizedUrlPreview(settings))
            InfoRow("设备名", settings.deviceName.ifBlank { "未设置" })
            InfoRow("提权方式", privilegeText(privilege))
            InfoRow("终端会话", "$terminalCount 个")
            InfoRow("投屏会话", screenText(screenState, screenCount))

            if (settings.serverUrl.isBlank()) {
                Text(
                    "尚未配置服务器地址：请先到「设置」页填写服务器地址与 Token。",
                    style = MaterialTheme.typography.bodySmall,
                    color = warnColor,
                )
            }

            val busy = connection is ConnectionState.Connected || connection is ConnectionState.Connecting
            Row(modifier = Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (busy) {
                    Button(onClick = { viewModel.disconnect() }, modifier = Modifier.weight(1f)) { Text("断开") }
                    OutlinedButton(onClick = { viewModel.reconnect() }, modifier = Modifier.weight(1f)) { Text("重连") }
                } else {
                    Button(
                        onClick = { viewModel.connect() },
                        modifier = Modifier.weight(1f),
                        enabled = settings.isConfigured,
                    ) { Text(if (connection is ConnectionState.Failed) "重试连接" else "连接") }
                    OutlinedButton(
                        onClick = { viewModel.reconnect() },
                        modifier = Modifier.weight(1f),
                        enabled = settings.isConfigured,
                    ) { Text("重连") }
                }
            }
            OutlinedButton(
                onClick = { viewModel.redetectPrivilege() },
                modifier = Modifier.fillMaxWidth(),
                enabled = !privilege.detecting,
            ) { Text(if (privilege.detecting) "正在检测权限…" else "重新检测权限") }
        }

        SectionCard(title = "使用提示") {
            Text(
                "• 本应用只作为 WebSocket 客户端主动连接你在设置里填写的服务器（wss://），不监听任何端口。",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                "• 终端、投屏、文件传输、应用管理等远程能力需要 Root（优先）或 Shizuku 授权；都未授权时仅本地界面可用。",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                "• 首次使用请到「权限引导」逐项完成授权；Android 14+ 的投屏授权每次会话都需要重新确认。",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

private fun normalizedUrlPreview(settings: AppSettings): String {
    val raw = settings.serverUrl
    if (raw.isBlank()) return "未配置"
    return try {
        ServerEndpoint.normalize(raw, settings.allowInsecureWs).wsUrl
    } catch (e: EndpointException) {
        "地址无效：${e.message}"
    }
}

private fun privilegeText(state: PrivilegeState): String = when (state.mode) {
    PrivilegeMode.ROOT -> "Root（uid=0，优先）"
    PrivilegeMode.SHIZUKU -> "Shizuku（${state.shizukuDetail}）"
    PrivilegeMode.NONE -> "未授权（仅本地界面可用）"
}

private fun screenText(state: ScreenSessionManager.UiState, count: Int): String = when (state) {
    ScreenSessionManager.UiState.Idle -> "$count 个"
    ScreenSessionManager.UiState.PermissionReady -> "0 个（已授权，等待控制端发起投屏）"
    ScreenSessionManager.UiState.Starting -> "正在启动…"
    is ScreenSessionManager.UiState.Running -> "投屏中（${state.width}x${state.height} @ ${state.frameRate}fps）"
    is ScreenSessionManager.UiState.Error -> "异常：${state.message}"
}