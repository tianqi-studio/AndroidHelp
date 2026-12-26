package com.androidhelp.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * 首次打开应用时的「授予全部权限」引导弹窗。
 *
 * - 点击「授予全部权限」：由 MainActivity 依次触发通知权限、电池优化白名单、Root 权限（及 Shizuku 授权）、投屏授权；
 * - 点击「跳过」（或点击弹窗外部 / 返回键）：关闭弹窗，稍后可在「权限」页逐项手动授权。
 */
@Composable
fun FirstLaunchPermissionDialog(
    onGrantAll: () -> Unit,
    onSkip: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onSkip,
        title = { Text("授予全部权限") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "为了正常进行远程控制，AndroidHelp 需要以下权限：",
                    style = MaterialTheme.typography.bodyMedium,
                )
                PermissionIntroLine("Root 权限（或 Shizuku 授权）", "终端、文件、应用管理等远程功能")
                PermissionIntroLine("通知权限", "前台服务常驻通知与断开 / 重连快捷操作（Android 13+）")
                PermissionIntroLine("电池优化白名单", "降低后台被系统限制或清理的概率，保持长连接")
                PermissionIntroLine("投屏授权", "远程查看与操控手机屏幕（Android 14+ 每次投屏需重新授权）")
                Text(
                    "点击「授予全部权限」后会依次弹出系统授权窗口（通知 → 电池优化 → Root → 投屏），每一步都可以选择拒绝或稍后返回；也可以点「跳过」，之后在「权限」页逐项授权。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onGrantAll) { Text("授予全部权限") }
        },
        dismissButton = {
            TextButton(onClick = onSkip) { Text("跳过") }
        },
    )
}

@Composable
private fun PermissionIntroLine(title: String, desc: String) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text("• ", style = MaterialTheme.typography.bodySmall)
        Column {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(
                desc,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}