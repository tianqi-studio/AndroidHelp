package com.androidhelp.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.androidhelp.privilege.ShizukuStatus
import com.androidhelp.screen.ScreenSessionManager
import com.androidhelp.ui.components.FirstLaunchPermissionDialog
import com.androidhelp.ui.components.FirstLaunchServerSetupDialog

/**
 * 单 Activity + Compose 多页面：
 * 首页 / 权限引导 / 设置 / 日志 / 调试（底部导航切换）。
 * 需要 Activity 上下文的能力（投屏授权、运行时通知权限、系统设置页跳转、首次启动权限引导）都集中在这里，
 * 再以回调形式传给 Compose 页面。
 */
class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    /** 首次启动「配置服务器」对话框是否显示（权限引导结束后由 Activity 侧置 true，Compose 读取并渲染） */
    private val serverSetupDialogVisible = mutableStateOf(false)

    // ------------------------------------------------------------------
    // 「授予全部权限」顺序引导的状态机（仅首次启动弹窗点「授予全部权限」时启用）
    // ------------------------------------------------------------------
    private var grantFlowActive = false
    private var grantStep = STEP_IDLE

    /** 投屏授权结果（MediaProjectionManager.createScreenCaptureIntent） */
    private val projectionLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        viewModel.onProjectionPermissionResult(result.resultCode, result.data)
        if (result.resultCode == RESULT_OK) {
            toast("投屏授权成功（每次授权仅可用于一次投屏会话）")
        } else {
            toast("已取消投屏授权")
        }
        if (grantFlowActive && grantStep == STEP_WAIT_SCREEN) {
            finishGrantFlow()
        }
    }

    /** Android 13+ 通知运行时权限 */
    private val notificationPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        viewModel.refreshSystemPerms()
        toast(if (granted) "通知权限已开启" else "通知权限被拒绝，可在系统设置中手动开启")
        if (grantFlowActive && grantStep == STEP_WAIT_NOTIFICATION) {
            grantStep = STEP_BATTERY
            advanceGrantFlow()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            AndroidHelpTheme {
                var currentTab by rememberSaveable { mutableStateOf(0) }
                val settings by viewModel.settings.collectAsStateWithLifecycle()
                val settingsLoaded by viewModel.settingsLoaded.collectAsStateWithLifecycle()
                var showFirstLaunchDialog by rememberSaveable { mutableStateOf(false) }
                var firstLaunchChecked by rememberSaveable { mutableStateOf(false) }
                val showServerSetupDialog = serverSetupDialogVisible.value

                // 等 DataStore 读出真实设置后再判断是否首次启动，避免默认值导致的弹窗闪烁
                LaunchedEffect(settingsLoaded) {
                    if (settingsLoaded && !firstLaunchChecked) {
                        firstLaunchChecked = true
                        if (!settings.firstLaunchPermissionPromptShown) {
                            showFirstLaunchDialog = true
                        } else if (!settings.firstLaunchServerSetupShown && settings.serverUrl.isBlank()) {
                            // 权限引导已展示过但还没配置服务器（例如从旧版本升级）：补一次「配置服务器」提示
                            serverSetupDialogVisible.value = true
                        }
                    }
                }

                MainScaffold(
                    viewModel = viewModel,
                    currentTab = currentTab,
                    onTabSelected = { currentTab = it },
                    onRequestProjectionAuth = { launchProjectionAuth() },
                    onRequestNotificationPermission = { requestNotificationPermission() },
                    onRequestBatteryWhitelist = { requestBatteryWhitelist() },
                    onOpenAppDetails = { openAppDetails() },
                    onOpenShizuku = { openShizuku() },
                )

                if (showFirstLaunchDialog) {
                    FirstLaunchPermissionDialog(
                        onGrantAll = {
                            showFirstLaunchDialog = false
                            viewModel.markFirstLaunchPermissionPromptShown()
                            currentTab = 1 // 切到「权限」页，方便实时看到各项授权状态
                            startGrantAllFlow()
                        },
                        onSkip = {
                            showFirstLaunchDialog = false
                            viewModel.markFirstLaunchPermissionPromptShown()
                            maybeShowServerSetupDialog()
                        },
                    )
                }

                if (showServerSetupDialog) {
                    FirstLaunchServerSetupDialog(
                        initialServerUrl = settings.serverUrl,
                        initialToken = settings.token,
                        onSave = { url, token ->
                            if (url.isBlank()) {
                                "请输入服务器地址（或点「跳过」稍后再填）"
                            } else {
                                val err = viewModel.saveConnectionConfig(url, token, settings.deviceName)
                                if (err == null) {
                                    viewModel.markFirstLaunchServerSetupShown()
                                    serverSetupDialogVisible.value = false
                                    toast("服务器配置已保存，可在「设置」页修改")
                                }
                                err
                            }
                        },
                        onSkip = {
                            viewModel.markFirstLaunchServerSetupShown()
                            serverSetupDialogVisible.value = false
                            toast("已跳过，可稍后在「设置」页填写服务器地址和 Token")
                        },
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.onResume()
        // 从「忽略电池优化」系统弹窗返回后继续「授予全部权限」流程
        if (grantFlowActive && grantStep == STEP_WAIT_BATTERY) {
            window.decorView.postDelayed({
                if (grantFlowActive && grantStep == STEP_WAIT_BATTERY) {
                    grantStep = STEP_ROOT
                    advanceGrantFlow()
                }
            }, 350L)
        }
    }

    // ------------------------------------------------------------------
    // 首次启动「授予全部权限」引导流程
    // ------------------------------------------------------------------

    private fun startGrantAllFlow() {
        grantFlowActive = true
        grantStep = STEP_NOTIFICATION
        toast("将依次请求：通知权限 → 电池优化白名单 → Root 权限 → 投屏授权")
        advanceGrantFlow()
    }

    private fun finishGrantFlow() {
        if (!grantFlowActive) return
        grantFlowActive = false
        grantStep = STEP_IDLE
        viewModel.refreshSystemPerms()
        viewModel.redetectPrivilege()
        toast("授权引导已完成，可在「权限」页查看各项授权状态")
        maybeShowServerSetupDialog()
    }

    /** 权限引导结束（授权完成或跳过）后：若首次启动且尚未配置服务器，弹出「配置服务器」对话框（可跳过）。 */
    private fun maybeShowServerSetupDialog() {
        val s = viewModel.settings.value
        if (!s.firstLaunchServerSetupShown && s.serverUrl.isBlank()) {
            serverSetupDialogVisible.value = true
        }
    }

    /** 推进授权流程；遇到需要等待系统弹窗/页面返回的步骤就停下，由对应回调再次调用本方法继续。 */
    private fun advanceGrantFlow() {
        if (!grantFlowActive) return
        when (grantStep) {
            STEP_NOTIFICATION -> {
                val needNotification = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    !NotificationManagerCompat.from(this).areNotificationsEnabled()
                if (needNotification) {
                    grantStep = STEP_WAIT_NOTIFICATION
                    requestNotificationPermission()
                } else {
                    grantStep = STEP_BATTERY
                    advanceGrantFlow()
                }
            }

            STEP_BATTERY -> {
                val pm = getSystemService(PowerManager::class.java)
                val ignored = pm?.isIgnoringBatteryOptimizations(packageName) == true
                if (!ignored) {
                    grantStep = STEP_WAIT_BATTERY
                    requestBatteryWhitelist()
                } else {
                    grantStep = STEP_ROOT
                    advanceGrantFlow()
                }
            }

            STEP_ROOT -> {
                grantStep = STEP_WAIT_ROOT
                viewModel.requestRootPermission { _ ->
                    runOnUiThread {
                        if (grantFlowActive && grantStep == STEP_WAIT_ROOT) {
                            // 如果安装了 Shizuku 且尚未授权，顺便请求授权（结果由 PrivilegeManager 的监听自动刷新，不阻塞后续步骤）
                            if (viewModel.privilegeState.value.shizukuStatus == ShizukuStatus.NOT_AUTHORIZED) {
                                viewModel.requestShizukuPermission()
                            }
                            grantStep = STEP_SCREEN
                            advanceGrantFlow()
                        }
                    }
                }
            }

            STEP_SCREEN -> {
                val ss = viewModel.screenState.value
                val busy = ss is ScreenSessionManager.UiState.Running || ss is ScreenSessionManager.UiState.Starting
                if (ss is ScreenSessionManager.UiState.PermissionReady || busy) {
                    finishGrantFlow()
                } else {
                    grantStep = STEP_WAIT_SCREEN
                    launchProjectionAuth()
                }
            }

            // 等待系统回调推进的步骤：什么都不做
            STEP_WAIT_NOTIFICATION, STEP_WAIT_BATTERY, STEP_WAIT_ROOT, STEP_WAIT_SCREEN -> Unit
            else -> finishGrantFlow()
        }
    }

    // ------------------------------------------------------------------
    // 系统交互
    // ------------------------------------------------------------------

    private fun launchProjectionAuth() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        if (mpm == null) {
            toast("系统不支持 MediaProjection")
            if (grantFlowActive && grantStep == STEP_WAIT_SCREEN) finishGrantFlow()
            return
        }
        try {
            projectionLauncher.launch(mpm.createScreenCaptureIntent())
        } catch (e: Exception) {
            toast("无法打开投屏授权弹窗：${e.message}")
            if (grantFlowActive && grantStep == STEP_WAIT_SCREEN) finishGrantFlow()
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } catch (e: Exception) {
                toast("请求通知权限失败：${e.message}")
                if (grantFlowActive && grantStep == STEP_WAIT_NOTIFICATION) {
                    grantStep = STEP_BATTERY
                    advanceGrantFlow()
                }
            }
        } else {
            viewModel.refreshSystemPerms()
            if (grantFlowActive && grantStep == STEP_WAIT_NOTIFICATION) {
                grantStep = STEP_BATTERY
                advanceGrantFlow()
            }
        }
    }

    private fun requestBatteryWhitelist() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm?.isIgnoringBatteryOptimizations(packageName) == true) {
            viewModel.refreshSystemPerms()
            return
        }
        try {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName"),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            // 某些厂商 ROM 没有实现上面这个 Intent：退回到电池优化设置列表页
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: ActivityNotFoundException) {
                openAppDetails()
            }
        }
    }

    private fun openAppDetails() {
        try {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            toast("无法打开应用详情设置：${e.message}")
        }
    }

    private fun openShizuku() {
        val launch = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        if (launch != null) {
            try {
                startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (_: Exception) {
            }
        }
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/zh-hans/download/"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            toast("无法打开浏览器：${e.message}")
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val STEP_IDLE = -1
        private const val STEP_NOTIFICATION = 0
        private const val STEP_WAIT_NOTIFICATION = 1
        private const val STEP_BATTERY = 2
        private const val STEP_WAIT_BATTERY = 3
        private const val STEP_ROOT = 4
        private const val STEP_WAIT_ROOT = 5
        private const val STEP_SCREEN = 6
        private const val STEP_WAIT_SCREEN = 7
    }
}