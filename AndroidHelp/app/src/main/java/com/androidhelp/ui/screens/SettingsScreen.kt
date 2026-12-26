package com.androidhelp.ui.screens

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.androidhelp.BuildConfig
import com.androidhelp.data.AppSettings
import com.androidhelp.protocol.Protocol
import com.androidhelp.ui.MainViewModel
import com.androidhelp.ui.StatusColors
import com.androidhelp.ui.components.InfoRow
import com.androidhelp.ui.components.SectionCard

@Composable
fun SettingsScreen(viewModel: MainViewModel) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()

    // 连接配置的本地编辑状态：设置加载/保存后同步回来
    var serverUrl by remember { mutableStateOf(settings.serverUrl) }
    var token by remember { mutableStateOf(settings.token) }
    var deviceName by remember { mutableStateOf(settings.deviceName) }
    var tokenVisible by remember { mutableStateOf(false) }
    var saveMessage by remember { mutableStateOf<String?>(null) }
    var saveFailed by remember { mutableStateOf(false) }

    LaunchedEffect(settings.serverUrl) { serverUrl = settings.serverUrl }
    LaunchedEffect(settings.token) { token = settings.token }
    LaunchedEffect(settings.deviceName) { deviceName = settings.deviceName }

    // 数值型参数
    var bitrateText by remember { mutableStateOf(settings.screenBitRateKbps.toString()) }
    var fpsText by remember { mutableStateOf(settings.screenFrameRate.toString()) }
    var intervalText by remember { mutableStateOf(settings.statusIntervalSec.toString()) }
    var projectionMsg by remember { mutableStateOf<String?>(null) }
    var projectionMsgOk by remember { mutableStateOf(true) }
    var intervalMsg by remember { mutableStateOf<String?>(null) }
    var intervalMsgOk by remember { mutableStateOf(true) }

    LaunchedEffect(settings.screenBitRateKbps) { bitrateText = settings.screenBitRateKbps.toString() }
    LaunchedEffect(settings.screenFrameRate) { fpsText = settings.screenFrameRate.toString() }
    LaunchedEffect(settings.statusIntervalSec) { intervalText = settings.statusIntervalSec.toString() }

    val dark = isSystemInDarkTheme()
    val okColor = if (dark) StatusColors.okDark else StatusColors.ok
    val errColor = if (dark) StatusColors.errDark else StatusColors.err

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("设置", style = MaterialTheme.typography.headlineSmall)

        // ---------------- 连接配置 ----------------
        SectionCard(title = "连接配置") {
            OutlinedTextField(
                value = serverUrl,
                onValueChange = { serverUrl = it },
                label = { Text("服务器地址") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                supportingText = {
                    Text("支持完整 URL（wss://host:port/path）；只填 host:port 或根路径时默认连接 wss://host:port/（根路径 /）")
                },
            )
            OutlinedTextField(
                value = token,
                onValueChange = { token = it },
                label = { Text("Token") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                visualTransformation = if (tokenVisible) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(onClick = { tokenVisible = !tokenVisible }) {
                        Text(if (tokenVisible) "隐藏" else "显示")
                    }
                },
                supportingText = { Text("连接时放入请求头 Authorization: Bearer <token>，不会拼接到 URL 中") },
            )
            OutlinedTextField(
                value = deviceName,
                onValueChange = { deviceName = it },
                label = { Text("设备名") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                supportingText = { Text("默认使用手机型号，显示在首页并随 hello / device.info 上报") },
            )
            Button(
                onClick = {
                    val err = viewModel.saveConnectionConfig(serverUrl, token, deviceName)
                    if (err == null) {
                        saveFailed = false
                        saveMessage = "已保存连接配置（若当前已连接，需重新连接后生效）"
                    } else {
                        saveFailed = true
                        saveMessage = err
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("保存连接配置") }
            saveMessage?.let {
                Text(it, color = if (saveFailed) errColor else okColor, style = MaterialTheme.typography.bodySmall)
            }
        }

        // ---------------- 连接行为 ----------------
        SectionCard(title = "连接行为") {
            SwitchRow(
                title = "自动重连",
                subtitle = "断线后按 1s→2s→4s→…→30s 指数退避重连；网络恢复时立即重连",
                checked = settings.autoReconnect,
                onCheckedChange = { viewModel.setAutoReconnect(it) },
            )
            SwitchRow(
                title = "允许明文 ws",
                subtitle = "默认开启：允许连接 ws:// 地址（如 frp/内网穿透节点、局域网 mock；Token 会明文传输）；关闭后仅允许加密的 wss://",
                checked = settings.allowInsecureWs,
                onCheckedChange = { viewModel.setAllowInsecureWs(it) },
            )
            SwitchRow(
                title = "开机自启",
                subtitle = "开机后若已配置服务器，自动启动前台服务并连接（需先手动打开一次 App）",
                checked = settings.bootStart,
                onCheckedChange = { viewModel.setBootStart(it) },
            )
        }

        // ---------------- 投屏参数 ----------------
        SectionCard(title = "投屏参数（默认值）") {
            Text("分辨率缩放", style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    AppSettings.SCALE_ORIGINAL to "原画",
                    AppSettings.SCALE_1080P to "1080p",
                    AppSettings.SCALE_720P to "720p",
                ).forEach { (value, label) ->
                    FilterChip(
                        selected = settings.screenScale == value,
                        onClick = { viewModel.setScreenScale(value) },
                        label = { Text(label) },
                    )
                }
            }
            Text(
                "1080p / 720p 表示短边上限（不放大）；控制端 screen.start 请求里的参数优先于这里的默认值。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = bitrateText,
                onValueChange = { bitrateText = it.filter { ch -> ch.isDigit() }.take(6) },
                label = { Text("码率（kbps，${AppSettings.MIN_BITRATE_KBPS}~${AppSettings.MAX_BITRATE_KBPS}）") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
            OutlinedTextField(
                value = fpsText,
                onValueChange = { fpsText = it.filter { ch -> ch.isDigit() }.take(3) },
                label = { Text("帧率（fps，${AppSettings.MIN_FPS}~${AppSettings.MAX_FPS}）") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
            Button(onClick = {
                val br = bitrateText.toIntOrNull()
                val fps = fpsText.toIntOrNull()
                when {
                    br == null || br !in AppSettings.MIN_BITRATE_KBPS..AppSettings.MAX_BITRATE_KBPS -> {
                        projectionMsgOk = false
                        projectionMsg = "码率必须是 ${AppSettings.MIN_BITRATE_KBPS}~${AppSettings.MAX_BITRATE_KBPS} 之间的整数（kbps）"
                    }
                    fps == null || fps !in AppSettings.MIN_FPS..AppSettings.MAX_FPS -> {
                        projectionMsgOk = false
                        projectionMsg = "帧率必须是 ${AppSettings.MIN_FPS}~${AppSettings.MAX_FPS} 之间的整数"
                    }
                    else -> {
                        viewModel.setScreenBitRateKbps(br)
                        viewModel.setScreenFrameRate(fps)
                        projectionMsgOk = true
                        projectionMsg = "已保存投屏参数：码率 ${br} kbps，帧率 ${fps} fps"
                    }
                }
            }) { Text("保存投屏参数") }
            projectionMsg?.let {
                Text(it, color = if (projectionMsgOk) okColor else errColor, style = MaterialTheme.typography.bodySmall)
            }
        }

        // ---------------- 状态上报 ----------------
        SectionCard(title = "状态上报") {
            OutlinedTextField(
                value = intervalText,
                onValueChange = { intervalText = it.filter { ch -> ch.isDigit() }.take(2) },
                label = { Text("上报间隔（秒，${AppSettings.MIN_STATUS_INTERVAL_SEC}~${AppSettings.MAX_STATUS_INTERVAL_SEC}）") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
            Button(onClick = {
                val v = intervalText.toIntOrNull()
                if (v == null || v !in AppSettings.MIN_STATUS_INTERVAL_SEC..AppSettings.MAX_STATUS_INTERVAL_SEC) {
                    intervalMsgOk = false
                    intervalMsg = "上报间隔必须是 ${AppSettings.MIN_STATUS_INTERVAL_SEC}~${AppSettings.MAX_STATUS_INTERVAL_SEC} 之间的整数（秒）"
                } else {
                    viewModel.setStatusIntervalSec(v)
                    intervalMsgOk = true
                    intervalMsg = "已保存状态上报间隔：$v 秒"
                }
            }) { Text("保存上报间隔") }
            intervalMsg?.let {
                Text(it, color = if (intervalMsgOk) okColor else errColor, style = MaterialTheme.typography.bodySmall)
            }
            Text(
                "连接期间按该间隔周期上报 device.status 事件；控制端也可用 device.status.get 随时按需查询。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // ---------------- 日志级别 ----------------
        SectionCard(title = "日志级别") {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf("DEBUG", "INFO", "WARN", "ERROR").forEach { level ->
                    FilterChip(
                        selected = settings.logLevel.equals(level, ignoreCase = true),
                        onClick = { viewModel.setLogLevel(level) },
                        label = { Text(level) },
                    )
                }
            }
            Text(
                "低于所选级别的日志不再记录；「日志」页还可按级别筛选已记录的日志。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // ---------------- 关于 ----------------
        SectionCard(title = "关于") {
            InfoRow("应用版本", "${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）")
            InfoRow("协议版本", "v${Protocol.VERSION}")
            InfoRow("应用包名", "com.androidhelp")
        }
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}