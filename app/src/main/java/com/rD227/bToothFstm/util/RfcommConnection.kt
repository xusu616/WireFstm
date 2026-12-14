package com.rD227.bToothFstm.util

import android.annotation.SuppressLint
import android.bluetooth.BluetoothSocket
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

/** A single socket and its streams. Allows JVM tests to exercise the real IO lifecycle. */
interface RfcommConnection : Closeable {
    val address: String
    val input: InputStream
    val output: OutputStream
    fun connect()
}

@SuppressLint("MissingPermission")
internal class AndroidRfcommConnection(private val socket: BluetoothSocket) : RfcommConnection {
    override val address: String get() = socket.remoteDevice.address
    override val input: InputStream get() = socket.inputStream
    override val output: OutputStream get() = socket.outputStream
    override fun connect() = socket.connect()
    override fun close() = socket.close()
}
