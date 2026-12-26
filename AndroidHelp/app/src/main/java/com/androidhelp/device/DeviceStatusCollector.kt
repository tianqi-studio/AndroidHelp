package com.androidhelp.device

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.app.KeyguardManager
import android.os.PowerManager
import com.androidhelp.connection.DeviceInfoProvider
import com.androidhelp.log.LogRepository
import com.androidhelp.privilege.PrivilegeManager
import com.androidhelp.protocol.BatteryInfo
import com.androidhelp.protocol.CpuInfo
import com.androidhelp.protocol.DeviceStatusPayload
import com.androidhelp.protocol.MemoryInfo
import com.androidhelp.protocol.NetworkInfo
import com.androidhelp.protocol.ScreenSizePayload
import com.androidhelp.protocol.ScreenStatusInfo
import com.androidhelp.protocol.StorageInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.Inet4Address
import java.net.Inet6Address
import kotlin.math.round

/**
 * 设备状态采集：电量/充电、CPU（/proc/stat 差分，首次采样无基准时 usagePercent=null）、
 * 内存（/proc/meminfo，失败回退 ActivityManager）、存储（StatFs）、网络类型与 IP、
 * 屏幕亮灭/解锁状态、运行时间、系统版本等。
 */
class DeviceStatusCollector(
    context: Context,
    private val log: LogRepository,
    private val privilegeManager: PrivilegeManager,
    private val deviceInfoProvider: DeviceInfoProvider,
) {
    private val appContext = context.applicationContext
    private val cpuLock = Any()

    @Volatile
    private var lastCpu: CpuSample? = null

    private data class CpuSample(val total: Long, val idle: Long)

    suspend fun collect(): DeviceStatusPayload = withContext(Dispatchers.IO) {
        val display = deviceInfoProvider.currentDisplayInfo()
        DeviceStatusPayload(
            timestamp = System.currentTimeMillis(),
            battery = readBattery(),
            cpu = readCpu(),
            memory = readMemory(),
            storage = readStorage(),
            network = readNetwork(),
            screen = readScreen(display),
            uptimeSeconds = SystemClock.elapsedRealtime() / 1000L,
            model = Build.MODEL ?: "unknown",
            androidVersion = Build.VERSION.RELEASE ?: "unknown",
            sdkInt = Build.VERSION.SDK_INT,
            privilegeMode = privilegeManager.mode.wire,
        )
    }

    private fun readBattery(): BatteryInfo {
        val bm = appContext.getSystemService(BatteryManager::class.java)
        val intent = runCatching {
            appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()

        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val percent: Int = when {
            level >= 0 && scale > 0 -> level * 100 / scale
            else -> bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        }.coerceIn(0, 100)

        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL ||
            (runCatching { bm?.isCharging }.getOrNull() == true)

        val plugged = when (intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) {
            BatteryManager.BATTERY_PLUGGED_AC -> "ac"
            BatteryManager.BATTERY_PLUGGED_USB -> "usb"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
            BatteryManager.BATTERY_PLUGGED_DOCK -> "dock"
            else -> "none"
        }

        val tempTenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val voltage = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1
        val healthCode = intent?.getIntExtra(BatteryManager.EXTRA_HEALTH, -1) ?: -1
        val health = when (healthCode) {
            2 -> "good"          // BATTERY_HEALTH_GOOD
            3 -> "overheat"      // BATTERY_HEALTH_OVERHEAT
            4 -> "dead"          // BATTERY_HEALTH_DEAD
            5 -> "over_voltage"  // BATTERY_HEALTH_OVER_VOLTAGE
            6 -> "failure"       // BATTERY_HEALTH_FAILURE
            7 -> "cold"          // BATTERY_HEALTH_COLD
            else -> "unknown"
        }
        return BatteryInfo(
            percent = percent,
            charging = charging,
            plugged = plugged,
            temperatureC = if (tempTenths != Int.MIN_VALUE) tempTenths / 10.0 else null,
            voltageMv = if (voltage > 0) voltage else null,
            health = health,
        )
    }

    private fun readCpu(): CpuInfo {
        val cores = Runtime.getRuntime().availableProcessors()
        var load1: Double? = null
        var load5: Double? = null
        var load15: Double? = null
        runCatching {
            val parts = File("/proc/loadavg").readText().trim().split(Regex("\\s+"))
            load1 = parts.getOrNull(0)?.toDoubleOrNull()
            load5 = parts.getOrNull(1)?.toDoubleOrNull()
            load15 = parts.getOrNull(2)?.toDoubleOrNull()
        }

        var usage: Double? = null
        runCatching {
            val line = File("/proc/stat").useLines { seq -> seq.firstOrNull { it.startsWith("cpu ") } }
            if (line != null) {
                val parts = line.trim().split(Regex("\\s+")).drop(1).mapNotNull { it.toLongOrNull() }
                if (parts.size >= 4) {
                    val total = parts.take(8).sum()
                    val idle = parts[3] + (parts.getOrNull(4) ?: 0L)
                    synchronized(cpuLock) {
                        val prev = lastCpu
                        if (prev != null && total > prev.total) {
                            val dTotal = total - prev.total
                            val dIdle = (idle - prev.idle).coerceIn(0L, dTotal)
                            usage = round1((dTotal - dIdle).toDouble() / dTotal * 100.0).coerceIn(0.0, 100.0)
                        }
                        lastCpu = CpuSample(total, idle)
                    }
                }
            }
        }.onFailure { log.d(TAG, "读取 CPU 使用率失败：${it.message}") }

        return CpuInfo(
            usagePercent = usage,
            cores = cores,
            load1 = load1,
            load5 = load5,
            load15 = load15,
        )
    }

    private fun readMemory(): MemoryInfo {
        var totalKb = 0L
        var availableKb = 0L
        runCatching {
            File("/proc/meminfo").forEachLine { line ->
                when {
                    line.startsWith("MemTotal:") -> totalKb = line.filter { it.isDigit() }.toLongOrNull() ?: 0L
                    line.startsWith("MemAvailable:") -> availableKb = line.filter { it.isDigit() }.toLongOrNull() ?: 0L
                }
            }
        }
        if (totalKb <= 0L) {
            runCatching {
                val am = appContext.getSystemService(ActivityManager::class.java)
                val mi = ActivityManager.MemoryInfo()
                am?.getMemoryInfo(mi)
                totalKb = mi.totalMem / 1024
                availableKb = mi.availMem / 1024
            }
        }
        val total = totalKb * 1024L
        val available = availableKb * 1024L
        val used = (total - available).coerceAtLeast(0L)
        val percent = if (total > 0) used.toDouble() / total * 100.0 else 0.0
        return MemoryInfo(totalBytes = total, availableBytes = available, usedBytes = used, usagePercent = round1(percent))
    }

    private fun readStorage(): StorageInfo {
        val total: Long
        val free: Long
        try {
            val stat = android.os.StatFs(Environment.getDataDirectory().absolutePath)
            total = stat.totalBytes
            free = stat.availableBytes
        } catch (e: Exception) {
            return StorageInfo(0, 0, 0, 0.0)
        }
        val used = (total - free).coerceAtLeast(0L)
        val percent = if (total > 0) used.toDouble() / total * 100.0 else 0.0
        return StorageInfo(totalBytes = total, freeBytes = free, usedBytes = used, usagePercent = round1(percent))
    }

    private fun readNetwork(): NetworkInfo {
        val cm = appContext.getSystemService(ConnectivityManager::class.java)
            ?: return NetworkInfo(connected = false, type = "none")
        val network = cm.activeNetwork ?: return NetworkInfo(connected = false, type = "none")
        val caps = cm.getNetworkCapabilities(network)
        val type = when {
            caps == null -> "none"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            else -> "other"
        }
        val ipv4 = ArrayList<String>()
        val ipv6 = ArrayList<String>()
        runCatching {
            cm.getLinkProperties(network)?.linkAddresses?.forEach { link ->
                val addr = link.address ?: return@forEach
                when (addr) {
                    is Inet4Address -> addr.hostAddress?.let { if (it.isNotBlank()) ipv4.add(it) }
                    is Inet6Address -> {
                        val clean = (addr.hostAddress ?: "").substringBefore('%')
                        if (clean.isNotBlank() && clean != "::1" && !clean.startsWith("fe80", ignoreCase = true)) {
                            ipv6.add(clean)
                        }
                    }
                }
            }
        }
        return NetworkInfo(connected = caps != null, type = type, ipv4 = ipv4, ipv6 = ipv6)
    }

    private fun readScreen(display: ScreenSizePayload): ScreenStatusInfo {
        val pm = appContext.getSystemService(PowerManager::class.java)
        val km = appContext.getSystemService(KeyguardManager::class.java)
        return ScreenStatusInfo(
            on = pm?.isInteractive ?: false,
            locked = km?.isKeyguardLocked ?: false,
            rotation = display.rotation,
            width = display.width,
            height = display.height,
        )
    }

    private fun round1(v: Double): Double = round(v * 10.0) / 10.0

    companion object {
        private const val TAG = "DeviceStatus"
    }
}