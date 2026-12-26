package com.androidhelp.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors = lightColorScheme(
    primary = Color(0xFF0F4C81),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD3E4F7),
    onPrimaryContainer = Color(0xFF0A2F50),
    secondary = Color(0xFF3B6E9C),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFDCE9F5),
    onSecondaryContainer = Color(0xFF102A42),
    error = Color(0xFFB3261E),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF8AB4F8),
    onPrimary = Color(0xFF0A2F50),
    primaryContainer = Color(0xFF1B3A5C),
    onPrimaryContainer = Color(0xFFD3E4F7),
    secondary = Color(0xFF9DC1E4),
    onSecondary = Color(0xFF102A42),
    secondaryContainer = Color(0xFF27455F),
    onSecondaryContainer = Color(0xFFDCE9F5),
    error = Color(0xFFF2B8B5),
)

/** 简洁工具风主题：深浅色跟随系统。 */
@Composable
fun AndroidHelpTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content,
    )
}

/** 状态语义色（供各页面统一使用）。 */
object StatusColors {
    val ok = Color(0xFF2E7D32)
    val okDark = Color(0xFF81C784)
    val warn = Color(0xFFB26A00)
    val warnDark = Color(0xFFFFB74D)
    val err = Color(0xFFC62828)
    val errDark = Color(0xFFEF9A9A)
    val idle = Color(0xFF757575)
    val idleDark = Color(0xFF9E9E9E)
}