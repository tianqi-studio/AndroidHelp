package com.androidhelp.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.androidhelp.privilege.PrivilegeMode
import com.androidhelp.ui.MainViewModel

/**
 * 调试页（可选功能）：不经过服务器，直接用提权身份打开本地 PTY 会话，
 * 提供输入框 + 文本输出，方便在手机上验证 PTY（job control / Ctrl+C / top / vim）是否可用。
 */
@Composable
fun DebugScreen(viewModel: MainViewModel) {
    val output by viewModel.debugOutput.collectAsStateWithLifecycle()
    val running by viewModel.debugRunning.collectAsStateWithLifecycle()
    val privilege by viewModel.privilegeState.collectAsStateWithLifecycle()
    var input by remember { mutableStateOf("") }
    var appendEnter by remember { mutableStateOf(true) }
    val scrollState = rememberScrollState()

    LaunchedEffect(output) {
        scrollState.scrollTo(scrollState.maxValue)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("调试", style = MaterialTheme.typography.headlineSmall)
        Text(
            "用于本地验证 PTY 终端（不经过服务器）。当前提权方式：${privilege.mode.displayName}。未获得 Root / Shizuku 授权时无法打开。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { viewModel.openDebugSession() },
                enabled = !running && privilege.mode != PrivilegeMode.NONE,
            ) { Text(if (running) "会话运行中" else "打开本地终端 80x24") }
            OutlinedButton(onClick = { viewModel.closeDebugSession() }, enabled = running) { Text("关闭会话") }
            OutlinedButton(onClick = { viewModel.clearDebugOutput() }) { Text("清空") }
        }
        OutlinedTextField(
            value = input,
            onValueChange = { input = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("输入（发送到 PTY，例如 id、tty、stty size、top、vim）") },
            singleLine = true,
            enabled = running,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = appendEnter, onCheckedChange = { appendEnter = it }, enabled = running)
            Text("发送时追加回车（\\n）", style = MaterialTheme.typography.bodySmall)
            Column(modifier = Modifier.weight(1f)) {}
            Button(
                onClick = {
                    viewModel.sendDebugInput(input, appendEnter)
                    input = ""
                },
                enabled = running && input.isNotEmpty(),
            ) { Text("发送") }
        }
        Text("输出（保留最近 64KB，可长按选择复制）", style = MaterialTheme.typography.titleSmall)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(8.dp),
        ) {
            SelectionContainer {
                Text(
                    text = output.ifEmpty { "（暂无输出）" },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    modifier = Modifier.fillMaxSize().verticalScroll(scrollState),
                )
            }
        }
    }
}