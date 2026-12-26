package com.androidhelp.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.androidhelp.log.LogEntry
import com.androidhelp.log.LogLevel
import com.androidhelp.log.LogRepository
import com.androidhelp.ui.MainViewModel
import com.androidhelp.ui.StatusColors

@Composable
fun LogScreen(viewModel: MainViewModel) {
    val logs by viewModel.logs.collectAsStateWithLifecycle()
    var filterLevel by remember { mutableStateOf<LogLevel?>(null) }
    val filtered = remember(logs, filterLevel) {
        val f = filterLevel
        if (f == null) logs else logs.filter { it.level.priority >= f.priority }
    }
    val context = LocalContext.current
    val listState = rememberLazyListState()

    LaunchedEffect(filtered.size) {
        if (filtered.isNotEmpty()) {
            listState.scrollToItem(filtered.size - 1)
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("日志", style = MaterialTheme.typography.headlineSmall)
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(selected = filterLevel == null, onClick = { filterLevel = null }, label = { Text("全部") })
            LogLevel.entries.forEach { level ->
                FilterChip(
                    selected = filterLevel == level,
                    onClick = { filterLevel = level },
                    label = { Text("${level.label}+") },
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    val text = viewModel.exportLogs(filtered)
                    if (text.isEmpty()) {
                        Toast.makeText(context, "没有可复制的日志", Toast.LENGTH_SHORT).show()
                    } else {
                        runCatching {
                            context.getSystemService(ClipboardManager::class.java)
                                ?.setPrimaryClip(ClipData.newPlainText("AndroidHelp 日志", text))
                        }.onSuccess {
                            Toast.makeText(context, "已复制 ${filtered.size} 条日志", Toast.LENGTH_SHORT).show()
                        }.onFailure {
                            Toast.makeText(context, "复制失败：${it.message}", Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                enabled = filtered.isNotEmpty(),
            ) { Text("复制当前列表") }
            OutlinedButton(onClick = { viewModel.clearLogs() }, enabled = logs.isNotEmpty()) { Text("清空") }
            Spacer(Modifier.weight(1f))
            Text(
                "${filtered.size}/${logs.size} 条",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.CenterVertically),
            )
        }
        Card(modifier = Modifier.fillMaxSize()) {
            if (filtered.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        "暂无日志（可在「设置」里把日志级别调到 DEBUG 查看更详细的信息）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(8.dp),
                ) {
                    items(filtered, key = { it.id }) { entry ->
                        LogRow(entry)
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    }
                }
            }
        }
    }
}

@Composable
private fun LogRow(entry: LogEntry) {
    val dark = isSystemInDarkTheme()
    val levelColor: Color = when (entry.level) {
        LogLevel.DEBUG -> if (dark) StatusColors.idleDark else StatusColors.idle
        LogLevel.INFO -> if (dark) Color(0xFF8AB4F8) else Color(0xFF0F4C81)
        LogLevel.WARN -> if (dark) StatusColors.warnDark else StatusColors.warn
        LogLevel.ERROR -> if (dark) StatusColors.errDark else StatusColors.err
    }
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = LogRepository.formatTime(entry.timeMs),
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = entry.level.label,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = levelColor,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = entry.tag,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Text(
            text = entry.message,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            lineHeight = 16.sp,
        )
    }
}