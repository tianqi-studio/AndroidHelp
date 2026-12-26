package com.androidhelp.ui

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels

/**
 * 系统投屏确认窗口的承载 Activity（透明、无界面、不进入最近任务）。
 *
 * 控制端发来 screen.start 且手机端还没有可用投屏令牌时，[com.androidhelp.screen.ScreenSessionManager]
 * 会通过 Root/Shizuku 的 `am start`（或普通 startActivity）拉起本 Activity，
 * 由本 Activity 调用 MediaProjectionManager.createScreenCaptureIntent() 弹出系统的投屏确认窗口。
 *
 * - 用户点「允许 / 立即开始」：结果经 MainViewModel.onProjectionPermissionResult 交回 ScreenSessionManager，
 *   正在等待的 screen.start 请求会自动继续启动投屏；
 * - 用户点「拒绝 / 取消」或按返回：返回 E_SCREEN_PERMISSION_REQUIRED 给控制端。
 */
class ProjectionConsentActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()
    private var resolved = false
    private var launched = false

    private val launcher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        resolved = true
        val ok = result.resultCode == Activity.RESULT_OK && result.data != null
        viewModel.onProjectionPermissionResult(if (ok) Activity.RESULT_OK else Activity.RESULT_CANCELED, result.data)
        Toast.makeText(this, if (ok) "已允许投屏，正在开始投屏…" else "已拒绝投屏授权", Toast.LENGTH_SHORT).show()
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 息屏/锁屏时也尽量把确认窗口弹出来（用户需先点亮/解锁才能点「允许」）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        if (savedInstanceState != null) {
            // Activity 重建时由 ActivityResultRegistry 恢复未完成的结果回调，不重复拉起系统弹窗
            launched = true
            return
        }
        if (!launched) {
            launched = true
            launchSystemConsent()
        }
    }

    private fun launchSystemConsent() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        if (mpm == null) {
            resolved = true
            viewModel.onProjectionPermissionResult(Activity.RESULT_CANCELED, null)
            Toast.makeText(this, "系统不支持投屏（MediaProjection）", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        try {
            launcher.launch(mpm.createScreenCaptureIntent())
        } catch (e: Exception) {
            resolved = true
            viewModel.onProjectionPermissionResult(Activity.RESULT_CANCELED, null)
            Toast.makeText(this, "无法打开系统投屏确认窗口：${e.message}", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // 未拿到结果就被销毁（例如用户返回/系统回收）：按“用户取消”通知等待中的投屏请求；配置重建不算取消
        if (!resolved && !isChangingConfigurations) {
            resolved = true
            viewModel.onProjectionPermissionResult(Activity.RESULT_CANCELED, null)
        }
    }
}
