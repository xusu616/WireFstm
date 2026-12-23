package com.rD227.bToothFstm.data

import androidx.compose.runtime.mutableStateListOf
import java.util.concurrent.atomic.AtomicLong

enum class LogFilter { ALL, SENT, RECEIVED }


object LogData {
    var recordLocalLogs = true
    private const val MAX_LINE_BYTES = 4096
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
        if (!recordLocalLogs && (direction == LogDirection.REQUEST || direction == LogDirection.EVENT)) return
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
    }

    // Replace only the unfinished row owned by this session. A clear or eviction starts a new row.
    fun appendSppFragment(previousId: Long?, address: String, text: String, bytes: ByteArray): Long? {
        val index = if (previousId == null) -1 else _logs.indexOfLast { it.id == previousId }
        val previous = _logs.getOrNull(index)
        val row = if (previous != null && requireNotNull(previous.byteCount) + bytes.size <= MAX_LINE_BYTES) {
            previous.copy(
                text = previous.text + text,
                byteCount = previous.byteCount + bytes.size,
                hex = previous.hex + " " + bytes.toHex()
            ).also { _logs[index] = it }
        } else {
            appendLog(LogDirection.RECEIVED, text, ConnectionType.CLASSIC, address, bytes)
            _logs.last()
        }
        return row.id.takeUnless { bytes.last() == 0x0a.toByte() }
    }

    fun clearLogs() {
        _logs.clear()
    }
}
