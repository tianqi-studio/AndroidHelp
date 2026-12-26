package com.androidhelp.connection

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import android.view.Surface
import com.androidhelp.BuildConfig
import com.androidhelp.privilege.PrivilegeManager
import com.androidhelp.privilege.PrivilegeMode
import com.androidhelp.protocol.DeviceInfoPayload
import com.androidhelp.protocol.Protocol
import com.androidhelp.protocol.ScreenSizePayload
import java.util.Locale

/** 采集设备基础信息（hello / device.info 事件的 payload 以及屏幕尺寸换算）。 */
class DeviceInfoProvider(
    private val context: Context,
    private val privilegeManager: PrivilegeManager,
) {
    /** 当前默认屏幕真实分辨率 / 密度 / 旋转（随系统旋转变化）。 */
    fun currentDisplayInfo(): ScreenSizePayload {
        val dm = context.getSystemService(DisplayManager::class.java)
        val display: Display? = dm?.getDisplay(Display.DEFAULT_DISPLAY)
        val size = Point()
        if (display != null) {
            @Suppress("DEPRECATION")
            display.getRealSize(size)
        }
        val metrics = context.resources.displayMetrics
        val w = if (size.x > 0) size.x else metrics.widthPixels
        val h = if (size.y > 0) size.y else metrics.heightPixels
        val rotation = display?.rotation ?: Surface.ROTATION_0
        return ScreenSizePayload(width = w, height = h, densityDpi = metrics.densityDpi, rotation = rotation)
    }

    fun buildDeviceInfoPayload(deviceName: String): DeviceInfoPayload {
        val ps = privilegeManager.state.value
        val (modeWire, summary) = when (ps.mode) {
            PrivilegeMode.ROOT -> "root" to "Root（uid=0）"
            PrivilegeMode.SHIZUKU -> "shizuku" to "Shizuku（${ps.shizukuDetail}）"
            PrivilegeMode.NONE -> "none" to "未授权（仅本地 UI 可用）"
        }
        val name = deviceName.trim().ifEmpty { Build.MODEL ?: "Android" }
        return DeviceInfoPayload(
            deviceName = name,
            model = Build.MODEL ?: "unknown",
            manufacturer = Build.MANUFACTURER ?: "unknown",
            brand = Build.BRAND ?: "unknown",
            androidVersion = Build.VERSION.RELEASE ?: "unknown",
            sdkInt = Build.VERSION.SDK_INT,
            appVersion = BuildConfig.VERSION_NAME,
            appVersionCode = BuildConfig.VERSION_CODE.toLong(),
            privilegeMode = modeWire,
            privilegeSummary = summary,
            screen = currentDisplayInfo(),
            kernelVersion = System.getProperty("os.version") ?: "unknown",
            protocolVersion = Protocol.VERSION,
            locale = Locale.getDefault().toLanguageTag(),
        )
    }
}