package com.androidhelp.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import com.androidhelp.ui.screens.DebugScreen
import com.androidhelp.ui.screens.HomeScreen
import com.androidhelp.ui.screens.LogScreen
import com.androidhelp.ui.screens.PermissionScreen
import com.androidhelp.ui.screens.SettingsScreen

private data class TabItem(val label: String, val icon: ImageVector)

private val TABS = listOf(
    TabItem("首页", Icons.Filled.Home),
    TabItem("权限", Icons.Filled.Lock),
    TabItem("设置", Icons.Filled.Settings),
    TabItem("日志", Icons.Filled.List),
    TabItem("调试", Icons.Filled.Build),
)

/** 底部导航 + 5 个页面的单 Activity 壳。 */
@Composable
fun MainScaffold(
    viewModel: MainViewModel,
    currentTab: Int,
    onTabSelected: (Int) -> Unit,
    onRequestProjectionAuth: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onRequestBatteryWhitelist: () -> Unit,
    onOpenAppDetails: () -> Unit,
    onOpenShizuku: () -> Unit,
) {
    Scaffold(
        bottomBar = {
            NavigationBar {
                TABS.forEachIndexed { index, tab ->
                    NavigationBarItem(
                        selected = currentTab == index,
                        onClick = { onTabSelected(index) },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                        label = { Text(tab.label) },
                    )
                }
            }
        }
    ) { innerPadding ->
        Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            when (currentTab) {
                0 -> HomeScreen(viewModel)
                1 -> PermissionScreen(
                    viewModel = viewModel,
                    onRequestProjectionAuth = onRequestProjectionAuth,
                    onRequestNotificationPermission = onRequestNotificationPermission,
                    onRequestBatteryWhitelist = onRequestBatteryWhitelist,
                    onOpenAppDetails = onOpenAppDetails,
                    onOpenShizuku = onOpenShizuku,
                )
                2 -> SettingsScreen(viewModel)
                3 -> LogScreen(viewModel)
                else -> DebugScreen(viewModel)
            }
        }
    }
}