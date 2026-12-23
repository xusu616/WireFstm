package com.rD227.bToothFstm.viewmodel

import android.bluetooth.BluetoothSocketException
import android.os.Build
import android.os.SystemClock
import com.rD227.bToothFstm.data.ConnectionType
import com.rD227.bToothFstm.data.LogDirection
import com.rD227.bToothFstm.data.TransportConfig
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal class TransportSession(
    private val generation: Long,
    val address: String,
    val type: ConnectionType,
    val detectedType: ConnectionType,
    val config: TransportConfig
) {
    var connectedAt: Long? = null
    var partialRowId: Long? = null
    private var sent = 0L
    private var received = 0L
    private var lastTx: Long? = null
    private var lastRx: Long? = null

    fun record(direction: LogDirection, size: Int) {
        when (direction) {
            LogDirection.SENT -> {
                sent += size
                lastTx = System.currentTimeMillis()
            }
            LogDirection.RECEIVED -> {
                received += size
                lastRx = System.currentTimeMillis()
            }
            else -> Unit
        }
    }

    fun summary(reason: String, cause: Throwable?): String = buildString {
        val duration = connectedAt?.let { SystemClock.elapsedRealtime() - it } ?: 0L
        val formatter = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)
        fun time(value: Long?) = value?.let { formatter.format(Date(it)) } ?: "-"
        append("DISCONNECT session=$generation reason=$reason ")
        when (type) {
            ConnectionType.CLASSIC -> append("transport=SPP uuid=${config.sppUuid}")
            ConnectionType.BLE -> append("transport=BLE service=${config.bleServiceUuid} char=${config.bleCharacteristicUuid}")
        }
        append(" durationMs=$duration txBytes=$sent rxBytes=$received lastTx=${time(lastTx)} lastRx=${time(lastRx)}")
        if (Build.VERSION.SDK_INT >= 34 && cause is BluetoothSocketException) {
            append(" socketErrorCode=${cause.errorCode}")
        }
    }
}
