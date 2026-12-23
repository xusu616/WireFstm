package com.rD227.bToothFstm.util

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import com.rD227.bToothFstm.data.ConnectionPhase
import com.rD227.bToothFstm.data.ConnectionType
import com.rD227.bToothFstm.data.ConnectionUiState
import com.rD227.bToothFstm.data.LogDirection
import com.rD227.bToothFstm.data.PendingSend
import com.rD227.bToothFstm.data.SendFailureReason
import com.rD227.bToothFstm.data.SendResult
import com.rD227.bToothFstm.data.TransportError
import com.rD227.bToothFstm.data.TransportErrorKind
import com.rD227.bToothFstm.data.TransportLogSink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/**
 * Owns the Classic Bluetooth (RFCOMM) connection lifecycle: socket creation,
 * connect, the writer/reader coroutines, and per-write timeouts. Bonding and
 * device-list updates are left to the caller. It reports back through
 * callbacks, mirroring [BleConnectionManager].
 */
@SuppressLint("MissingPermission")
class ClassicConnectionManager(
    private val adapter: BluetoothAdapter?,
    private val scope: CoroutineScope,
    private val onState: (ConnectionUiState) -> Unit,
    private val onConnected: (String) -> Unit,
    private val onSendComplete: (PendingSend, SendResult) -> Unit,
    private val onLog: TransportLogSink,
    private val isPending: (Long) -> Boolean,
    private val onFailed: (Long, TransportError) -> Unit,
    private val socketFactory: (BluetoothDevice, UUID) -> RfcommConnection = { device, uuid ->
        AndroidRfcommConnection(device.createRfcommSocketToServiceRecord(uuid))
    },
) {
    @Volatile
    private var activeGeneration = 0L

    private var classicSocket: RfcommConnection? = null
    private var classicSendChannel: Channel<PendingSend>? = null
    private var classicConnectJob: Job? = null
    private var classicWriterJob: Job? = null
    private var classicReaderJob: Job? = null
    private var classicDecoder: Utf8StreamDecoder? = null

    @JvmOverloads
    fun connect(device: BluetoothDevice, generation: Long, sppUuid: UUID, cancelDiscovery: Boolean = true) {
        activeGeneration = generation
        event(device.address, "CONNECT_BEGIN session=$generation transport=SPP/RFCOMM uuid=$sppUuid")
        onState(ConnectionUiState(ConnectionPhase.CONNECTING, device.address, ConnectionType.CLASSIC))
        try {
            event(device.address, "SDP_CACHED uuids=${device.uuids?.joinToString() ?: "unknown (not proof of absence)"}")
            if (cancelDiscovery) adapter?.cancelDiscovery()
        } catch (error: SecurityException) {
            fail(
                generation,
                TransportError(TransportErrorKind.SECURITY_ERROR, "SPP discovery/UUID access failed", error)
            )
            return
        }

        classicConnectJob?.cancel()
        classicConnectJob = scope.launch(Dispatchers.IO) {
            var socket: RfcommConnection? = null
            try {
                socket = socketFactory(device, sppUuid)
                withContext(Dispatchers.Main.immediate) {
                    if (generation != activeGeneration) {
                        safeCloseSocket(socket)
                        return@withContext
                    }
                    classicSocket = socket
                }
                if (generation != activeGeneration) {
                    safeCloseSocket(socket)
                    return@launch
                }
                socket.connect()
                // Acquire both streams from this connected socket before publishing CONNECTED.
                val input = socket.input
                val output = socket.output
                withContext(Dispatchers.Main.immediate) {
                    if (generation != activeGeneration || classicSocket !== socket) {
                        safeCloseSocket(socket)
                        return@withContext
                    }
                    check(socket.address == device.address) { "RFCOMM socket target changed" }
                    event(device.address, "CONNECT_OK session=$generation transport=SPP/RFCOMM uuid=$sppUuid streams=ready")
                    startIo(socket, input, output, device.address, generation)
                }
            } catch (error: CancellationException) {
                safeCloseSocket(socket)
                throw error
            } catch (error: SecurityException) {
                safeCloseSocket(socket)
                withContext(Dispatchers.Main.immediate) {
                    if (generation == activeGeneration) {
                        fail(
                            generation,
                            TransportError(
                                TransportErrorKind.SECURITY_ERROR,
                                "SPP connect/streams permission denied: ${error.message}", error
                            )
                        )
                    }
                }
            } catch (error: IOException) {
                safeCloseSocket(socket)
                withContext(Dispatchers.Main.immediate) {
                    if (generation == activeGeneration) {
                        fail(
                            generation,
                            TransportError(
                                TransportErrorKind.CONNECTION_FAILED,
                                "SPP connect/streams failed: ${error.message}", error
                            )
                        )
                    }
                }
            }
        }
    }

    fun enqueue(pending: PendingSend, generation: Long) {
        if (generation != activeGeneration || pending.address != classicSocket?.address ||
            pending.type != ConnectionType.CLASSIC) {
            onSendComplete(pending, SendResult.Failed(pending.requestId,
                SendFailureReason.DISCONNECTED, "SPP session/target no longer matches"))
            return
        }
        val channel = classicSendChannel
        val queued = channel?.trySend(pending)
        if (queued == null || queued.isFailure) {
            onSendComplete(
                pending,
                SendResult.Failed(
                    pending.requestId,
                    if (channel == null || queued?.exceptionOrNull() != null) {
                        SendFailureReason.DISCONNECTED
                    } else {
                        SendFailureReason.QUEUE_FULL
                    },
                    if (channel == null || queued?.exceptionOrNull() != null) {
                        "Classic writer is unavailable"
                    } else {
                        "Send queue is full"
                    }
                )
            )
        }
    }

    fun close() {
        activeGeneration++
        classicSendChannel?.cancel()
        classicSendChannel = null
        classicConnectJob?.cancel()
        classicConnectJob = null
        classicWriterJob?.cancel()
        classicWriterJob = null
        classicReaderJob?.cancel()
        classicReaderJob = null
        val socket = classicSocket
        classicSocket = null
        safeCloseSocket(socket)
        classicDecoder = null
    }

    fun hasSocket(): Boolean = classicSocket != null

    fun takeTail(): String = classicDecoder?.finish().orEmpty()

    private fun fail(generation: Long, error: TransportError) {
        if (generation != activeGeneration) return
        onFailed(generation, error)
    }

    private fun startIo(
        socket: RfcommConnection,
        input: InputStream,
        output: OutputStream,
        address: String,
        generation: Long
    ) {
        val channel = Channel<PendingSend>(CHANNEL_CAPACITY)
        classicSendChannel = channel
        val decoder = Utf8StreamDecoder()
        classicDecoder = decoder
        onState(ConnectionUiState(ConnectionPhase.CONNECTED, address, ConnectionType.CLASSIC))
        onConnected(address)

        classicWriterJob = scope.launch(Dispatchers.IO) {
            try {
                for (pending in channel) {
                    val writable = withContext(Dispatchers.Main.immediate) {
                        generation == activeGeneration && classicSocket === socket &&
                            pending.address == address && isPending(pending.requestId)
                    }
                    if (!writable) continue
                    // A child of this writer owns exactly one write. No shared timer across sockets.
                    val deadline = launch(Dispatchers.Main.immediate) {
                        delay(CLASSIC_SEND_TIMEOUT_MS)
                        if (generation == activeGeneration && classicSocket === socket && isPending(pending.requestId)) {
                            fail(generation, TransportError(TransportErrorKind.WRITE_TIMEOUT,
                                "SPP write/flush exceeded ${CLASSIC_SEND_TIMEOUT_MS}ms request=${pending.requestId}"))
                        }
                    }
                    try {
                        output.write(pending.payload)
                        output.flush()
                    } finally {
                        deadline.cancel()
                    }
                    withContext(Dispatchers.Main.immediate) {
                        if (generation == activeGeneration && classicSocket === socket && isPending(pending.requestId)) {
                            onLog(LogDirection.SENT, pending.payload.toString(Charsets.UTF_8),
                                ConnectionType.CLASSIC, address, pending.payload, pending.requestId)
                            onSendComplete(pending, SendResult.Sent(pending.requestId))
                        }
                    }
                }
            } catch (error: SecurityException) {
                withContext(Dispatchers.Main.immediate) {
                    fail(generation, TransportError(TransportErrorKind.SECURITY_ERROR,
                        "SPP write permission denied: ${error.message}", error))
                }
            } catch (error: IOException) {
                withContext(Dispatchers.Main.immediate) {
                    fail(generation, TransportError(TransportErrorKind.WRITE_FAILED,
                        "SPP write failed: ${error.message}", error))
                }
            }
        }

        classicReaderJob = scope.launch(Dispatchers.IO) {
            val buffer = ByteArray(CLASSIC_READ_BUFFER_SIZE)
            try {
                withContext(Dispatchers.Main.immediate) {
                    if (generation == activeGeneration) event(address, "RX_LOOP_STARTED session=$generation independent=IO")
                }
                while (isActive) {
                    val count = input.read(buffer)
                    if (count < 0) {
                        withContext(Dispatchers.Main.immediate) {
                            if (generation == activeGeneration) {
                                fail(
                                    generation,
                                    TransportError(
                                        TransportErrorKind.REMOTE_DISCONNECTED,
                                        "SPP read returned EOF"
                                    )
                                )
                            }
                        }
                        return@launch
                    }
                    if (count == 0) continue
                    // The reader waits for this block, so the buffer cannot be overwritten here.
                    withContext(Dispatchers.Main.immediate) {
                        if (generation == activeGeneration) {
                            // RFCOMM read boundaries are arbitrary. Keep the LF byte (and any CR)
                            // with its line, and publish an unterminated fragment immediately.
                            var start = 0
                            for (index in 0 until count) {
                                if (buffer[index] != 0x0a.toByte() && index != count - 1) continue
                                val fragment = buffer.copyOfRange(start, index + 1)
                                onLog(LogDirection.RECEIVED, decoder.decode(fragment),
                                    ConnectionType.CLASSIC, address, fragment, null)
                                start = index + 1
                            }
                        }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: SecurityException) {
                withContext(Dispatchers.Main.immediate) {
                    if (generation == activeGeneration) {
                        fail(
                            generation,
                            TransportError(
                                TransportErrorKind.SECURITY_ERROR,
                                "SPP read permission denied: ${error.message}", error
                            )
                        )
                    }
                }
            } catch (error: IOException) {
                withContext(Dispatchers.Main.immediate) {
                    if (generation == activeGeneration) {
                        fail(
                            generation,
                            TransportError(
                                TransportErrorKind.IO_ERROR,
                                "SPP read failed: ${error.message}", error
                            )
                        )
                    }
                }
            }
        }
    }

    private fun event(address: String, text: String) {
        onLog(LogDirection.EVENT, text, ConnectionType.CLASSIC, address, null, null)
    }

    private fun safeCloseSocket(socket: RfcommConnection?) {
        try {
            socket?.close()
        } catch (_: IOException) {
            // The resource is already unusable.
        }
    }

    private companion object {
        const val CHANNEL_CAPACITY = 32
        const val CLASSIC_SEND_TIMEOUT_MS = 5_000L
        const val CLASSIC_READ_BUFFER_SIZE = 1024
    }
}
