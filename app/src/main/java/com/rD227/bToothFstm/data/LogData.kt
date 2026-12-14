package com.rD227.bToothFstm.data

import androidx.compose.runtime.mutableStateListOf
import java.util.concurrent.atomic.AtomicLong

enum class LogFilter { ALL, SENT, RECEIVED }


//It is a global object for trans LogData between the CommandScreen and the LogScreen.
object LogData {
    private const val MAX_LOG_ENTRIES = 500

    private val nextLogId = AtomicLong(0L)
    private val _logs = mutableStateListOf<LogEntry>()
    val logs: List<LogEntry>
        get() = _logs

    fun displayedLogs(filter: LogFilter): List<LogEntry> = when (filter) {
        LogFilter.ALL -> _logs
        LogFilter.SENT -> _logs.filter { it.direction == LogDirection.SENT }
        LogFilter.RECEIVED -> _logs.filter { it.direction == LogDirection.RECEIVED }
    }

    fun appendLog(
        direction: LogDirection,
        text: String,
        type: ConnectionType,
        address: String,
        bytes: ByteArray? = null,
        requestId: Long? = null
    ) {
        if (text.isEmpty() && bytes?.isNotEmpty() != true) return
        _logs.add(
            LogEntry(
                id = nextLogId.incrementAndGet(),
                timestamp = System.currentTimeMillis(),
                direction = direction,
                text = text,
                type = type,
                address = address,
                byteCount = bytes?.size,
                hex = bytes?.toHex(),
                requestId = requestId
            )
        )
        while (_logs.size > MAX_LOG_ENTRIES) _logs.removeAt(0)
        val entry = _logs.last()
        android.util.Log.d("BluetoothTransport", "${entry.direction} ${entry.type} ${entry.address}" +
            " request=${entry.requestId} bytes=${entry.byteCount} HEX=${entry.hex} TEXT=${entry.text}")
    }

    fun clearLogs() {
        _logs.clear()
    }
}
