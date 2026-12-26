package com.androidhelp.ui.screens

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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.androidhelp.privilege.PrivilegeMode
import com.androidhelp.privilege.ShizukuStatus
import com.androidhelp.screen.ScreenSessionManager
import com.androidhelp.ui.MainViewModel
import com.androidhelp.ui.StatusColors
import com.androidhelp.ui.components.SectionCard
import com.androidhelp.ui.components.StatusLine

@Composable
fun PermissionScreen(
    viewModel: MainViewModel,
    onRequestProjectionAuth: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onRequestBatteryWhitelist: () -> Unit,
    onOpenAppDetails: () -> Unit,
    onOpenShizuku: () -> Unit,
) {
    val privilege by viewModel.privilegeState.collectAsStateWithLifecycle()
    val screenState by viewModel.screenState.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val perms by viewModel.systemPerms.collectAsStateWithLifecycle()
    val ss: ScreenSessionManager.UiState = screenState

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
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("权限引导", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            TextButton(onClick = { viewModel.redetectPrivilege() }, enabled = !privilege.detecting) {
                Text(if (privilege.detecting) "检测中…" else "重新检测")
            }
        }
        Text(
            "启动时、回到前台时以及点击「重新检测」时自动检测；root 优先，Shizuku 兜底。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // ---------------- Root ----------------
        SectionCard(title = "Root 状态") {
            StatusLine(
                color = if (privilege.rootAvailable) okColor else idleColor,
                text = if (privilege.rootAvailable) "Root 可用（优先使用）" else "未获取 Root",
            )
            Text(privilege.rootDetail, style = MaterialTheme.typography.bodySmall)
            Text(
                "检测方式：执行 su -c id 并确认返回 uid=0。首次使用可能需要在 root 管理器（如 Magisk / KernelSU）的弹窗中允许本应用。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            privilege.message?.let { msg ->
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (privilege.rootAvailable) okColor else warnColor,
                )
            }
            Text(
                "点击下方按钮会执行 su -c id 向 root 管理器发起授权请求，请在弹窗中点击「允许」；设备未 root、无 su 或拒绝授权时会提示未获得 Root 权限。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(
                onClick = { viewModel.requestRootPermission() },
                enabled = !privilege.rootRequesting && !privilege.detecting,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (privilege.rootRequesting) "正在请求 Root 权限…" else "请求 Root 权限")
            }
        }

        // ---------------- Shizuku ----------------
        SectionCard(title = "Shizuku 状态") {
            val (shColor, shText) = when (privilege.shizukuStatus) {
                ShizukuStatus.AUTHORIZED -> okColor to privilege.shizukuStatus.label
                ShizukuStatus.NOT_AUTHORIZED -> warnColor to privilege.shizukuStatus.label
                ShizukuStatus.NOT_RUNNING -> warnColor to privilege.shizukuStatus.label
                ShizukuStatus.NOT_INSTALLED -> idleColor to privilege.shizukuStatus.label
                ShizukuStatus.INCOMPATIBLE -> errColor to privilege.shizukuStatus.label
                ShizukuStatus.UNKNOWN -> idleColor to privilege.shizukuStatus.label
            }
            StatusLine(color = shColor, text = shText)
            Text(privilege.shizukuDetail, style = MaterialTheme.typography.bodySmall)
            when (privilege.shizukuStatus) {
                ShizukuStatus.NOT_INSTALLED -> {
                    Button(onClick = onOpenShizuku) { Text("安装 Shizuku") }
                }
                ShizukuStatus.NOT_RUNNING -> {
                    Button(onClick = onOpenShizuku) { Text("打开 Shizuku 并启动服务") }
                    Text(
                        "Android 11+ 可在系统「开发者选项 → 无线调试」中启动 Shizuku；手机重启后需要重新启动。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                ShizukuStatus.NOT_AUTHORIZED -> {
                    Button(onClick = { viewModel.requestShizukuPermission() }) { Text("请求授权") }
                    Text(
                        "点击后在 Shizuku 的授权弹窗中选择「允许」。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                ShizukuStatus.AUTHORIZED -> {
                    if (privilege.mode != PrivilegeMode.SHIZUKU) {
                        Text(
                            "Shizuku 已授权；当前 Root 优先，Shizuku 作为备用后端。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                ShizukuStatus.INCOMPATIBLE -> {
                    Text(
                        "当前 Shizuku 版本无法启动特权进程（newProcess 接口已被移除）。请降级到仍支持该接口的 Shizuku 版本，或改用 Root。",
                        style = MaterialTheme.typography.bodySmall,
                        color = errColor,
                    )
                }
                ShizukuStatus.UNKNOWN -> Unit
            }
        }

        // ---------------- 投屏授权 ----------------
        SectionCard(title = "投屏授权（MediaProjection）") {
            val (sColor, sText) = when (ss) {
                ScreenSessionManager.UiState.Idle -> idleColor to "未授权"
                ScreenSessionManager.UiState.PermissionReady -> okColor to "已授权（等待控制端发起投屏）"
                ScreenSessionManager.UiState.Starting -> warnColor to "正在启动投屏…"
                is ScreenSessionManager.UiState.Running -> okColor to "投屏中 ${ss.width}x${ss.height}"
                is ScreenSessionManager.UiState.Error -> errColor to "异常：${ss.message}"
            }
            StatusLine(color = sColor, text = sText)
            Text(
                "控制端每次请求投屏（screen.start）时，手机端会自动弹出系统投屏确认窗口，点「允许」即开始投屏；也可以在这里提前点「授权投屏」预授权一次。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Android 14+ 要求：每个投屏会话都必须由用户确认一次（一次授权令牌只能创建一次 VirtualDisplay），投屏停止或连接断开后下次请求会再次弹窗确认。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val busy = ss is ScreenSessionManager.UiState.Running || ss is ScreenSessionManager.UiState.Starting
            Button(onClick = onRequestProjectionAuth, enabled = !busy) {
                Text(
                    when (ss) {
                        ScreenSessionManager.UiState.Idle, is ScreenSessionManager.UiState.Error -> "授权投屏"
                        ScreenSessionManager.UiState.PermissionReady -> "重新授权"
                        else -> "投屏进行中…"
                    }
                )
            }
        }

        // ---------------- 通知权限 ----------------
        SectionCard(title = "通知权限") {
            StatusLine(
                color = if (perms.notificationsEnabled) okColor else warnColor,
                text = if (perms.notificationsEnabled) "已开启" else "未开启",
            )
            Text(
                "前台服务常驻通知（连接状态、断开/重连按钮、停止投屏按钮）依赖通知权限；Android 13+ 需要运行时授权。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!perms.notificationsEnabled) {
                Button(onClick = onRequestNotificationPermission) { Text("开启通知权限") }
            }
        }

        // ---------------- 电池优化白名单 ----------------
        SectionCard(title = "电池优化白名单") {
            StatusLine(
                color = if (perms.batteryOptimizationIgnored) okColor else warnColor,
                text = if (perms.batteryOptimizationIgnored) "已忽略电池优化（在白名单中）" else "未加入白名单",
            )
            Text(
                "未加入白名单时，系统在后台可能限制网络与前台服务，导致长连接被断开。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!perms.batteryOptimizationIgnored) {
                Button(onClick = onRequestBatteryWhitelist) { Text("加入白名单") }
            } else {
                OutlinedButton(onClick = onRequestBatteryWhitelist) { Text("重新检查") }
            }
        }

        // ---------------- 开机自启 ----------------
        SectionCard(title = "开机自启") {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(if (settings.bootStart) "已开启" else "未开启", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "开机后若已配置服务器，自动启动前台服务并连接",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = settings.bootStart, onCheckedChange = { viewModel.setBootStart(it) })
            }
            Text(
                "注意：安装后必须先手动打开一次 App，系统才会向它发送开机广播；部分厂商系统还需要在「自启动管理」里手动允许（请到系统设置中查找，本应用不硬编码厂商设置页）。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(onClick = onOpenAppDetails) { Text("打开应用详情设置") }
        }
    }
}