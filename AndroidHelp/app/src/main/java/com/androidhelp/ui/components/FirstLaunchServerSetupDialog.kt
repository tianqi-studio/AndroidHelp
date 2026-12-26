package com.androidhelp.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * 首次启动引导第二步：权限引导结束（授权完成或跳过）后，提示输入服务器地址与设备 Token（可选择「跳过」）。
 *
 * @param initialServerUrl 预填的服务器地址（一般来自现有设置，首次为空）
 * @param initialToken 预填的设备 Token
 * @param onSave 点击「保存」时回调，返回 null 表示保存成功并关闭弹窗；返回非 null 为错误提示（显示在弹窗内）
 * @param onSkip 点击「跳过」/点击弹窗外部/返回键时回调
 */
@Composable
fun FirstLaunchServerSetupDialog(
    initialServerUrl: String,
    initialToken: String,
    onSave: (serverUrl: String, token: String) -> String?,
    onSkip: () -> Unit,
) {
    var serverUrl by rememberSaveable { mutableStateOf(initialServerUrl) }
    var token by rememberSaveable { mutableStateOf(initialToken) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onSkip,
        title = { Text("配置服务器") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "权限设置已完成。填写服务器地址和设备 Token 后，回到首页点「连接」即可开始远程协助；也可以现在跳过，稍后在「设置」页填写。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = serverUrl,
                    onValueChange = {
                        serverUrl = it
                        error = null
                    },
                    label = { Text("服务器地址") },
                    placeholder = { Text("ws://xg-2.frp.one:30342/ 或 wss://your.server:8443/") },
                    supportingText = { Text("默认已允许明文 ws://；支持完整 URL，根路径为 /") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = token,
                    onValueChange = {
                        token = it
                        error = null
                    },
                    label = { Text("设备 Token") },
                    supportingText = { Text("控制台「设置」页里的设备接入 Token（可留空）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let { msg ->
                    Text(
                        text = msg,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val err = onSave(serverUrl.trim(), token.trim())
                error = err
            }) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onSkip) { Text("跳过") }
        },
    )
}
