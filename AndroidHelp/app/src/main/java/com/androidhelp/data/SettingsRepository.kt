package com.androidhelp.data

import android.content.Context
import android.os.Build
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "androidhelp_settings")

/** 设置读写仓库：基于 DataStore Preferences，对外暴露只读 Flow 与逐项更新方法。 */
class SettingsRepository(private val context: Context) {

    private object Keys {
        val SERVER_URL = stringPreferencesKey("server_url")
        val TOKEN = stringPreferencesKey("token")
        val DEVICE_NAME = stringPreferencesKey("device_name")
        val AUTO_RECONNECT = booleanPreferencesKey("auto_reconnect")
        val ALLOW_INSECURE_WS = booleanPreferencesKey("allow_insecure_ws")
        val BOOT_START = booleanPreferencesKey("boot_start")
        val SCREEN_SCALE = stringPreferencesKey("screen_scale")
        val SCREEN_BITRATE_KBPS = intPreferencesKey("screen_bitrate_kbps")
        val SCREEN_FPS = intPreferencesKey("screen_fps")
        val STATUS_INTERVAL_SEC = intPreferencesKey("status_interval_sec")
        val LOG_LEVEL = stringPreferencesKey("log_level")
        val FIRST_LAUNCH_PERM_PROMPT_SHOWN = booleanPreferencesKey("first_launch_perm_prompt_shown")
        val FIRST_LAUNCH_SERVER_SETUP_SHOWN = booleanPreferencesKey("first_launch_server_setup_shown")
    }

    val settings: Flow<AppSettings> = context.settingsDataStore.data
        .catch { e ->
            if (e is IOException) emit(emptyPreferences()) else throw e
        }
        .map { p -> toSettings(p) }

    private fun toSettings(p: Preferences): AppSettings {
        val defaultName = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android"
        return AppSettings(
            serverUrl = p[Keys.SERVER_URL] ?: "",
            token = p[Keys.TOKEN] ?: "",
            deviceName = p[Keys.DEVICE_NAME] ?: defaultName,
            autoReconnect = p[Keys.AUTO_RECONNECT] ?: true,
            allowInsecureWs = p[Keys.ALLOW_INSECURE_WS] ?: true,
            bootStart = p[Keys.BOOT_START] ?: false,
            screenScale = p[Keys.SCREEN_SCALE] ?: AppSettings.SCALE_720P,
            screenBitRateKbps = p[Keys.SCREEN_BITRATE_KBPS] ?: 4000,
            screenFrameRate = p[Keys.SCREEN_FPS] ?: 30,
            statusIntervalSec = p[Keys.STATUS_INTERVAL_SEC] ?: 5,
            logLevel = p[Keys.LOG_LEVEL] ?: "INFO",
            firstLaunchPermissionPromptShown = p[Keys.FIRST_LAUNCH_PERM_PROMPT_SHOWN] ?: false,
            firstLaunchServerSetupShown = p[Keys.FIRST_LAUNCH_SERVER_SETUP_SHOWN] ?: false,
        )
    }

    suspend fun setServerUrl(value: String) = edit { it[Keys.SERVER_URL] = value.trim() }
    suspend fun setToken(value: String) = edit { it[Keys.TOKEN] = value.trim() }
    suspend fun setDeviceName(value: String) = edit { it[Keys.DEVICE_NAME] = value.trim() }
    suspend fun setAutoReconnect(value: Boolean) = edit { it[Keys.AUTO_RECONNECT] = value }
    suspend fun setAllowInsecureWs(value: Boolean) = edit { it[Keys.ALLOW_INSECURE_WS] = value }
    suspend fun setBootStart(value: Boolean) = edit { it[Keys.BOOT_START] = value }
    suspend fun setScreenScale(value: String) = edit {
        it[Keys.SCREEN_SCALE] = if (value in AppSettings.SCREEN_SCALES) value else AppSettings.SCALE_720P
    }

    suspend fun setScreenBitRateKbps(value: Int) = edit {
        it[Keys.SCREEN_BITRATE_KBPS] = value.coerceIn(AppSettings.MIN_BITRATE_KBPS, AppSettings.MAX_BITRATE_KBPS)
    }

    suspend fun setScreenFrameRate(value: Int) = edit {
        it[Keys.SCREEN_FPS] = value.coerceIn(AppSettings.MIN_FPS, AppSettings.MAX_FPS)
    }

    suspend fun setStatusIntervalSec(value: Int) = edit {
        it[Keys.STATUS_INTERVAL_SEC] = value.coerceIn(
            AppSettings.MIN_STATUS_INTERVAL_SEC,
            AppSettings.MAX_STATUS_INTERVAL_SEC,
        )
    }

    suspend fun setLogLevel(value: String) = edit { it[Keys.LOG_LEVEL] = value }

    suspend fun setFirstLaunchPermissionPromptShown(value: Boolean) = edit {
        it[Keys.FIRST_LAUNCH_PERM_PROMPT_SHOWN] = value
    }

    suspend fun setFirstLaunchServerSetupShown(value: Boolean) = edit {
        it[Keys.FIRST_LAUNCH_SERVER_SETUP_SHOWN] = value
    }

    private suspend fun edit(block: (androidx.datastore.preferences.core.MutablePreferences) -> Unit) {
        context.settingsDataStore.edit { block(it) }
    }
}