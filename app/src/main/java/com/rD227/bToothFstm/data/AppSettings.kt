package com.rD227.bToothFstm.data

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.edit

data class AppSettingsState(
    val autoChecksum: Boolean = false,
    val lineEnding: LineEnding = LineEnding.NONE,
    val hexMode: Boolean = false,
    val sortByRssi: Boolean = true,
    val filterUnknownDevices: Boolean = false,
    val showCrlf: Boolean = false,
    val autoScrollLogs: Boolean = true,
    val showTimestamps: Boolean = true,
    val recordLocalLogs: Boolean = true
) {
    val appendCrlf: Boolean get() = lineEnding == LineEnding.CRLF
}

class AppSettingsManager(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var settings by mutableStateOf(load())
        private set

    private fun load(): AppSettingsState {
        return AppSettingsState(
            autoChecksum = prefs.getBoolean(KEY_AUTO_CHECKSUM, false),
            lineEnding = when {
                prefs.getBoolean(KEY_APPEND_CRLF, false) -> LineEnding.CRLF
                prefs.getBoolean(KEY_APPEND_LF, false) -> LineEnding.LF
                else -> LineEnding.NONE
            },
            hexMode = prefs.getBoolean(KEY_HEX_MODE, false),
            sortByRssi = prefs.getBoolean(KEY_SORT_BY_RSSI, true),
            filterUnknownDevices = prefs.getBoolean(KEY_FILTER_UNKNOWN_DEVICES, false),
            showCrlf = prefs.getBoolean(KEY_SHOW_CRLF, false),
            autoScrollLogs = prefs.getBoolean(KEY_AUTO_SCROLL_LOGS, true),
            showTimestamps = prefs.getBoolean(KEY_SHOW_TIMESTAMPS, true),
            recordLocalLogs = prefs.getBoolean(KEY_LOCAL_LOGS, true)
        )
    }

    fun updateAutoChecksum(value: Boolean) {
        settings = settings.copy(autoChecksum = value)
        prefs.edit { putBoolean(KEY_AUTO_CHECKSUM, value) }
    }

    fun updateAppendCrlf(value: Boolean) {
        if (value || settings.appendCrlf) {
            updateLineEnding(if (value) LineEnding.CRLF else LineEnding.NONE)
        }
    }

    fun updateLineEnding(value: LineEnding) {
        settings = settings.copy(lineEnding = value)
        prefs.edit {
            putBoolean(KEY_APPEND_CRLF, value == LineEnding.CRLF)
            putBoolean(KEY_APPEND_LF, value == LineEnding.LF)
        }
    }

    fun updateHexMode(value: Boolean) {
        settings = settings.copy(hexMode = value)
        prefs.edit { putBoolean(KEY_HEX_MODE, value) }
    }

    fun updateSortByRssi(value: Boolean) {
        settings = settings.copy(sortByRssi = value)
        prefs.edit { putBoolean(KEY_SORT_BY_RSSI, value) }
    }

    fun updateFilterUnknownDevices(value: Boolean) {
        settings = settings.copy(filterUnknownDevices = value)
        prefs.edit { putBoolean(KEY_FILTER_UNKNOWN_DEVICES, value) }
    }

    fun updateLocalLogs(value: Boolean) {
        settings = settings.copy(recordLocalLogs = value)
        prefs.edit { putBoolean(KEY_LOCAL_LOGS, value) }
    }

    fun updateShowCrlf(value: Boolean) {
        settings = settings.copy(showCrlf = value)
        prefs.edit { putBoolean(KEY_SHOW_CRLF, value) }
    }

    fun updateAutoScrollLogs(value: Boolean) {
        settings = settings.copy(autoScrollLogs = value)
        prefs.edit { putBoolean(KEY_AUTO_SCROLL_LOGS, value) }
    }

    fun updateShowTimestamps(value: Boolean) {
        settings = settings.copy(showTimestamps = value)
        prefs.edit { putBoolean(KEY_SHOW_TIMESTAMPS, value) }
    }

    companion object {
        private const val PREFS_NAME = "wire_fstm_settings"
        private const val KEY_AUTO_CHECKSUM = "key_auto_checksum"
        private const val KEY_APPEND_CRLF = "key_append_crlf"
        private const val KEY_APPEND_LF = "key_append_lf"
        private const val KEY_HEX_MODE = "key_hex_mode"
        private const val KEY_SORT_BY_RSSI = "key_sort_by_rssi"
        private const val KEY_FILTER_UNKNOWN_DEVICES = "key_filter_unknown_devices"
        private const val KEY_LOCAL_LOGS = "record_local_logs"
        private const val KEY_SHOW_CRLF = "key_show_crlf"
        private const val KEY_AUTO_SCROLL_LOGS = "key_auto_scroll_logs"
        private const val KEY_SHOW_TIMESTAMPS = "key_show_timestamps"
    }
}

@Composable
fun rememberAppSettingsManager(): AppSettingsManager {
    val context = LocalContext.current.applicationContext
    return remember { AppSettingsManager(context) }
}
