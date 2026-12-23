package com.rD227.bToothFstm.util

import android.Manifest
import androidx.lifecycle.viewModelScope
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.launch
import com.rD227.bToothFstm.data.toHex
import com.rD227.bToothFstm.data.ConnectionMode
import com.rD227.bToothFstm.data.AppSettingsState
import com.rD227.bToothFstm.data.STANDARD_SPP_UUID
import com.rD227.bToothFstm.data.UuidUpdateResult
import android.app.Application
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Looper
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.longClick
import android.content.ClipboardManager
import androidx.compose.ui.geometry.Offset
import kotlinx.coroutines.delay
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.rD227.bToothFstm.data.AppSettingsManager
import com.rD227.bToothFstm.data.ConnectionPhase
import com.rD227.bToothFstm.data.ConnectionType
import com.rD227.bToothFstm.data.LineEnding
import com.rD227.bToothFstm.data.LogData
import com.rD227.bToothFstm.data.LogDirection
import com.rD227.bToothFstm.data.ScanData.BleDevice
import com.rD227.bToothFstm.data.SendResult
import com.rD227.bToothFstm.data.TransportErrorKind
import com.rD227.bToothFstm.ui.screens.QuickCommandSection
import com.rD227.bToothFstm.ui.screens.CommandScreen
import com.rD227.bToothFstm.viewmodel.CommandViewModel
import com.rD227.bToothFstm.data.QuickCommand
import com.rD227.bToothFstm.ui.screens.LogCRLFDisplay
import com.rD227.bToothFstm.ui.screens.LogScreen
import com.rD227.bToothFstm.ui.screens.formatLogEntry
import com.rD227.bToothFstm.viewmodel.ScanViewModel
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue

/** Software-only transport tests: no radio, device installation or STM32 is involved. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
class BluetoothEchoTest {
    private val fixture = EchoFixture()

    @After
    fun tearDown() = fixture.close()

    @Test
    fun idleAndDuplicateConnect_leaveOneReaderWithoutHeartbeat() {
        val socket = TestRfcommConnection()
        fixture.connect(socket)
        fixture.awaitConnected()
        fixture.vm.connectDevice(BleDevice("same", ADDRESS, -30, deviceType = ConnectionType.CLASSIC))
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.HOURS)
        assertEquals(ConnectionPhase.CONNECTED, fixture.vm.connectionState.phase)
        assertEquals(1, fixture.requestedUuids.size)
        assertEquals(1, socket.inputLookups)
        assertTrue(socket.writtenBytes().isEmpty())
        socket.receive("OK".toByteArray())
        await { LogData.logs.any { it.text == "OK" } }
        fixture.vm.disconnectDevice()
        val summary = LogData.logs.single { it.text.startsWith("DISCONNECT ") }.text
        assertTrue(summary.contains("USER_DISCONNECT"))
        assertTrue(summary.contains("rxBytes=2"))
        assertTrue(summary.contains("txBytes=0"))
        assertTrue(summary.contains("uuid=$STANDARD_SPP_UUID"))
    }

    @Test
    fun repeatedHold_isSingleAndDoesNotCrossReconnect() {
        val socket = TestRfcommConnection()
        fixture.connect(socket)
        fixture.awaitConnected()
        val vm = fixture.vm
        val main = shadowOf(Looper.getMainLooper())
        repeat(2) {
            vm.viewModelScope.launch { vm.repeatCommand(QuickCommand("go", "1"), AppSettingsState()) }
        }
        repeat(4) { index ->
            if (index > 0) main.idleFor(100, TimeUnit.MILLISECONDS)
            await { LogData.logs.count { it.direction == LogDirection.SENT } >= index + 1 }
        }
        assertEquals("1111", socket.writtenBytes().decodeToString())
        vm.disconnectDevice()
        val next = TestRfcommConnection()
        fixture.connect(next)
        fixture.awaitConnected()
        main.idleFor(1, TimeUnit.MINUTES)
        assertTrue(next.writtenBytes().isEmpty())
    }

    @Test
    fun deviceSpecificUuidAndMode_overrideDiscoveryAndIgnoreUnrelatedChanges() {
        val vm = fixture.vm
        val custom = UUID.randomUUID()
        assertTrue(vm.saveProfile(ADDRESS, ConnectionMode.SPP, ConnectionType.CLASSIC,
            "bad", "bad", custom.toString()) is UuidUpdateResult.Success)
        val persisted = ScanViewModel(fixture.app).profileFor(ADDRESS)
        assertEquals(ConnectionMode.SPP, persisted.mode)
        assertEquals(custom, persisted.config.sppUuid)
        val socket = TestRfcommConnection()
        fixture.connect(socket, ConnectionType.BLE)
        fixture.awaitConnected()
        assertEquals(custom, fixture.requestedUuids.single())
        val other = "12:34:56:78:9A:BB"
        assertEquals(ConnectionMode.AUTO, vm.profileFor(other).mode)
        assertEquals(STANDARD_SPP_UUID, vm.profileFor(other).config.sppUuid)
        vm.saveProfile(other, ConnectionMode.BLE, ConnectionType.CLASSIC, "", "", custom.toString())
        val service = UUID.randomUUID().toString()
        val characteristic = UUID.randomUUID().toString()
        assertTrue(vm.saveProfile(ADDRESS, ConnectionMode.SPP, ConnectionType.BLE,
            service, characteristic, "bad") is UuidUpdateResult.Success)
        assertEquals(service, vm.profileFor(ADDRESS).config.bleServiceUuid.toString())
        assertFalse(socket.closed)
        vm.saveProfile(ADDRESS, ConnectionMode.SPP, ConnectionType.CLASSIC, "", "", STANDARD_SPP_UUID.toString())
        assertTrue(socket.closed)
        assertTrue(LogData.logs.any { it.text.contains("CONFIG_CHANGED") })
        assertEquals(STANDARD_SPP_UUID, ScanViewModel(fixture.app).profileFor(ADDRESS).config.sppUuid)
    }

    @Test
    fun stalledWrite_timesOutOnlyItsOwnSocket() {
        val gate = CountDownLatch(1)
        val first = TestRfcommConnection(flushGate = gate)
        fixture.connect(first)
        fixture.awaitConnected()
        fixture.vm.sendPlainText("old", LineEnding.NONE)
        await { first.writtenBytes().isNotEmpty() }
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(3, TimeUnit.SECONDS)
        fixture.vm.disconnectDevice()
        val second = TestRfcommConnection(flushGate = CountDownLatch(1))
        fixture.connect(second)
        fixture.awaitConnected()
        fixture.vm.sendPlainText("new", LineEnding.NONE)
        await { second.writtenBytes().isNotEmpty() }
        gate.countDown()
        main.idleFor(3, TimeUnit.SECONDS)
        assertEquals(ConnectionPhase.CONNECTED, fixture.vm.connectionState.phase)
        main.idleFor(3, TimeUnit.SECONDS)
        assertEquals(TransportErrorKind.WRITE_TIMEOUT, fixture.vm.connectionState.error?.kind)
        assertTrue(second.closed)
        assertEquals("new", second.writtenBytes().decodeToString())
        assertFalse(LogData.logs.any { it.direction == LogDirection.SENT })
    }

    @Test
    fun forcedBle_usesGattAndIgnoresSppChanges() {
        val vm = fixture.vm
        val service = UUID.randomUUID().toString()
        val characteristic = UUID.randomUUID().toString()
        assertTrue(vm.saveProfile(ADDRESS, ConnectionMode.BLE, ConnectionType.BLE,
            service, characteristic, "bad") is UuidUpdateResult.Success)
        vm.connectDevice(BleDevice("dual", ADDRESS, -40, deviceType = ConnectionType.CLASSIC))
        assertEquals(ConnectionType.BLE, vm.connectionType)
        assertEquals(ConnectionPhase.CONNECTING, vm.connectionState.phase)
        assertTrue(fixture.requestedUuids.isEmpty())
        assertTrue(LogData.logs.any { it.text.contains("transport=BLE service=$service") })
        vm.saveProfile(ADDRESS, ConnectionMode.BLE, ConnectionType.CLASSIC, "", "", UUID.randomUUID().toString())
        assertEquals(ConnectionPhase.CONNECTING, vm.connectionState.phase)
        vm.saveProfile(ADDRESS, ConnectionMode.BLE, ConnectionType.BLE, service, UUID.randomUUID().toString(), "")
        assertEquals(ConnectionPhase.DISCONNECTED, vm.connectionState.phase)
    }

    @Test
    fun localDiagnosticsOff_keepsTxAndRxAndNeverSendsVerificationBytes() {
        val socket = TestRfcommConnection()
        LogData.recordLocalLogs = false
        try {
            fixture.connect(socket)
            fixture.awaitConnected()
            fixture.vm.sendPlainText("1", LineEnding.NONE)
            await { fixture.vm.lastSendResult is SendResult.Sent }
            socket.receive("OK".toByteArray())
            await { LogData.logs.any { it.direction == LogDirection.RECEIVED } }
            assertEquals(listOf(LogDirection.SENT, LogDirection.RECEIVED), LogData.logs.map { it.direction })
            assertEquals("1", socket.writtenBytes().decodeToString())
        } finally {
            LogData.recordLocalLogs = true
        }
    }

    @Test
    fun connectTimeout_closesBlockedSocketAndNamesReason() {
        val blocked = TestRfcommConnection(connectGate = CountDownLatch(1))
        fixture.connect(blocked)
        await { blocked.connectStarted.count == 0L }
        shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.SECONDS)
        assertTrue(blocked.closed)
        assertEquals(TransportErrorKind.SETUP_TIMEOUT, fixture.vm.connectionState.error?.kind)
        assertTrue(LogData.logs.any { it.text.contains("reason=SETUP_TIMEOUT") })
    }

    @Test
    fun releaseDuringBlockedSend_doesNotQueueHoldAndCallbackCanReconnect() {
        val gate = CountDownLatch(1)
        val first = TestRfcommConnection(flushGate = gate)
        val next = TestRfcommConnection()
        fixture.connect(first)
        fixture.awaitConnected()
        val vm = fixture.vm
        vm.sendPlainText("old", LineEnding.NONE) { fixture.connect(next) }
        await { first.writtenBytes().isNotEmpty() }
        val hold = vm.viewModelScope.launch { vm.repeatCommand(QuickCommand("go", "1"), AppSettingsState()) }
        shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
        hold.cancel()
        assertFalse(LogData.logs.any { it.direction == LogDirection.REQUEST && it.text == "1" })
        vm.disconnectDevice()
        gate.countDown()
        fixture.awaitConnected()
        vm.sendPlainText("new", LineEnding.NONE)
        await { vm.lastSendResult is SendResult.Sent }
        assertEquals("new", next.writtenBytes().decodeToString())
    }

    @Test
    fun readFailure_preservesOriginalExceptionAndSessionTotals() {
        val failure = IOException("bt socket closed, read return: -1")
        val socket = TestRfcommConnection(readFailure = failure)
        fixture.connect(socket)
        fixture.awaitConnected()
        fixture.vm.sendPlainText("1", LineEnding.NONE)
        await { fixture.vm.lastSendResult is SendResult.Sent }
        socket.receive("OK\r\n".toByteArray())
        socket.receive(byteArrayOf())
        await { fixture.vm.connectionState.phase == ConnectionPhase.ERROR }
        assertSame(failure, fixture.vm.connectionState.error?.cause)
        val summary = LogData.logs.single { it.text.startsWith("DISCONNECT ") }.text
        assertTrue(summary.contains("reason=READ_ERROR"))
        assertTrue(summary.contains("txBytes=1 rxBytes=4"))
        assertFalse(summary.contains("lastRx=-"))
        assertTrue(LogData.logs.any { it.text.contains(failure.toString()) })
    }

    @Test
    fun connected_isPublishedOnlyAfterConnectAndBothStreamsAreReady() {
        val socket = TestRfcommConnection(connectGate = CountDownLatch(1))
        fixture.connect(socket)
        await { fixture.vm.connectionState.phase == ConnectionPhase.CONNECTING }
        assertFalse(socket.connected)
        socket.connectGate.countDown()
        fixture.awaitConnected()
        assertTrue(socket.connected)
        assertEquals(1, socket.inputLookups)
        assertEquals(1, socket.outputLookups)
        assertEquals(UUID.fromString("00001101-0000-1000-8000-00805f9b34fb"), fixture.requestedUuids.single())
    }

    @Test
    fun missingInputStream_doesNotPublishConnectedAndPreservesException() {
        val failure = IOException("test stream acquisition failure")
        fixture.connect(TestRfcommConnection(inputFailure = failure))
        await { fixture.vm.connectionState.phase == ConnectionPhase.ERROR }
        assertSame(failure, fixture.vm.connectionState.error?.cause)
        assertFalse(LogData.logs.any { it.text.startsWith("CONNECT_OK") })
        assertTrue(LogData.logs.any { it.text.contains("java.io.IOException: test stream acquisition failure") })
    }

    @Test
    fun blockingRead_doesNotBlockWriteAndLocalWriteIsNotAReply() {
        val socket = TestRfcommConnection()
        fixture.connect(socket)
        fixture.awaitConnected()
        await { socket.readStarted.count == 0L }
        assertEquals(0, socket.writtenBytes().size) // No automatic READ/STATUS/startup handshake.
        fixture.vm.sendPlainText("hello", LineEnding.NONE)
        await { fixture.vm.lastSendResult is SendResult.Sent }
        assertArrayEquals("hello".toByteArray(), socket.writtenBytes())
        assertEquals(1, socket.inputLookups)
        assertEquals(1, socket.outputLookups)
        assertFalse(LogData.logs.any { it.direction == LogDirection.RECEIVED })
        socket.receive("[STM32] hello\r\n".toByteArray())
        await { LogData.logs.any { it.direction == LogDirection.RECEIVED } }
        val rx = LogData.logs.single { it.direction == LogDirection.RECEIVED }
        assertEquals("[STM32] hello\r\n", rx.text)
        assertEquals(15, rx.byteCount)
        assertEquals("5B 53 54 4D 33 32 5D 20 68 65 6C 6C 6F 0D 0A", rx.hex)
    }

    @Test
    fun splitAndCoalescedReads_preserveEveryByteAndDoNotRequireJson() {
        val socket = TestRfcommConnection()
        fixture.connect(socket)
        fixture.awaitConnected()
        val chunks = listOf("[STM".toByteArray(), "32] hello\r\n[STM32] READ\r\n".toByteArray(),
            byteArrayOf(0xE4.toByte()), byteArrayOf(0xB8.toByte(), 0xAD.toByte(), 0xFF.toByte(), 0))
        chunks.forEach(socket::receive)
        await { LogData.logs.lastOrNull()?.text?.endsWith('\u0000') == true }
        val rx = LogData.logs.filter { it.direction == LogDirection.RECEIVED }
        assertEquals("[STM32] hello\r\n[STM32] READ\r\n中\uFFFD\u0000", rx.joinToString("") { it.text })
        assertEquals(listOf("[STM32] hello\r\n", "[STM32] READ\r\n", "中\uFFFD\u0000"), rx.map { it.text })
        assertEquals(chunks.joinToString(" ") { it.toHex() }, rx.joinToString(" ") { it.hex!! })
        assertEquals("E4 B8 AD FF 00", formatLogEntry(rx[2], LogCRLFDisplay.CLEAN, hexMode = true))
    }

    @Test
    fun eof_disconnectsAndReconnectCreatesFreshReaderAndWriter() {
        val first = TestRfcommConnection()
        fixture.connect(first)
        fixture.awaitConnected()
        first.receive(byteArrayOf()) // EOF in the fake stream.
        await { fixture.vm.connectionState.phase == ConnectionPhase.ERROR }
        assertEquals(TransportErrorKind.REMOTE_DISCONNECTED, fixture.vm.connectionState.error?.kind)
        assertTrue(first.closed)
        val second = TestRfcommConnection()
        fixture.connect(second)
        fixture.awaitConnected()
        fixture.vm.sendPlainText("STATUS", LineEnding.CRLF)
        await { fixture.vm.lastSendResult is SendResult.Sent }
        assertArrayEquals("STATUS\r\n".toByteArray(), second.writtenBytes())
        assertEquals(0, first.writtenBytes().size)
        second.receive("[STM32] STATUS\r\n".toByteArray())
        await { LogData.logs.any { it.direction == LogDirection.RECEIVED && it.text == "[STM32] STATUS\r\n" } }
    }

    @Test
    fun flushFailure_isNotLoggedAsSuccessfulSendAndRetainsStackTrace() {
        val failure = IOException("test flush failure")
        fixture.connect(TestRfcommConnection(flushFailure = failure))
        fixture.awaitConnected()
        fixture.vm.sendPlainText("hello", LineEnding.LF)
        await { fixture.vm.connectionState.phase == ConnectionPhase.ERROR }
        assertSame(failure, fixture.vm.connectionState.error?.cause)
        assertTrue(fixture.vm.lastSendResult is SendResult.Failed)
        assertFalse(LogData.logs.any { it.direction == LogDirection.SENT })
        assertTrue(LogData.logs.any { it.text.contains("java.io.IOException: test flush failure") })
    }

    @Test
    fun pairedDevice_connectsWithoutCancellingDiscoveryWhenOnlyConnectIsGranted() {
        fixture.vm.stopScan()
        val adapter = fixture.app.getSystemService(BluetoothManager::class.java).adapter
        assertTrue(adapter.startDiscovery())
        shadowOf(fixture.app).denyPermissions(Manifest.permission.BLUETOOTH_SCAN)
        assertFalse(fixture.vm.hasPermission)
        assertTrue(fixture.vm.canConnect)
        fixture.connect(TestRfcommConnection())
        fixture.awaitConnected()
        assertTrue(adapter.isDiscovering)
    }

    @Test
    fun disconnectWhileConnectIsBlocked_doesNotLaterResurrectConnection() {
        val socket = TestRfcommConnection(connectGate = CountDownLatch(1))
        fixture.connect(socket)
        await { socket.connectStarted.count == 0L }
        fixture.vm.disconnectDevice()
        socket.connectGate.countDown()
        await { socket.closed }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(ConnectionPhase.DISCONNECTED, fixture.vm.connectionState.phase)
        assertFalse(LogData.logs.any { it.text.startsWith("CONNECT_OK") })
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
class QuickCommandTest {
    @get:Rule val compose = createComposeRule()
    private val fixture = EchoFixture()

    @After
    fun tearDown() = fixture.close()

    @Test
    fun devicePicker_showsSystemBondsOnFirstOpenWithoutScanning() {
        fixture.vm.stopScan()
        val adapter = fixture.app.getSystemService(BluetoothManager::class.java).adapter
        val device = adapter.getRemoteDevice(ADDRESS)
        shadowOf(device).setName("HC-06")
        shadowOf(adapter).setBondedDevices(setOf(device))
        val coldStart = ScanViewModel(fixture.app)
        val commands = CommandViewModel(fixture.app)

        compose.setContent { CommandScreen(coldStart, commands) }
        compose.onNodeWithContentDescription("选择设备").performClick()
        compose.onNodeWithText("HC-06").assertExists()
        compose.onNodeWithText("已配对", substring = true).assertExists()
        assertFalse(coldStart.isScanning)
    }

    @Test
    fun controlToolbar_savesSppForSelectedBond() {
        fixture.vm.stopScan()
        val adapter = fixture.app.getSystemService(BluetoothManager::class.java).adapter
        val device = adapter.getRemoteDevice(ADDRESS)
        shadowOf(device).setType(BluetoothDevice.DEVICE_TYPE_LE)
        shadowOf(adapter).setBondedDevices(setOf(device))
        val vm = fixture.vm
        val commands = CommandViewModel(fixture.app)
        compose.setContent { CommandScreen(vm, commands) }
        compose.onNodeWithContentDescription("连接方式与 UUID").performClick()
        compose.onNodeWithText("经典蓝牙 SPP").performClick()
        compose.onNodeWithText("保存方式和 SPP").performClick()
        compose.runOnIdle {
            assertEquals(ConnectionType.CLASSIC, vm.deviceChoices.single().deviceType)
            assertEquals(ConnectionMode.SPP, vm.profileFor(ADDRESS).mode)
        }
    }

    @Test
    fun logLongPressCopiesOneAndSelectionCopiesInDisplayOrder() {
        fixture.vm.stopScan()
        LogData.clearLogs()
        LogData.appendLog(LogDirection.RECEIVED, "A", ConnectionType.CLASSIC, ADDRESS)
        LogData.appendLog(LogDirection.RECEIVED, "B", ConnectionType.CLASSIC, ADDRESS)
        compose.setContent { LogScreen() }
        val clipboard = fixture.app.getSystemService(ClipboardManager::class.java)
        compose.onNodeWithText("A").performTouchInput { longClick() }
        compose.runOnIdle { assertEquals("A", clipboard.primaryClip?.getItemAt(0)?.text.toString()) }
        compose.onNodeWithText("B").performClick()
        compose.onNodeWithText("A").performClick()
        compose.onNodeWithContentDescription("复制所选消息").performClick()
        compose.runOnIdle { assertEquals("A\nB", clipboard.primaryClip?.getItemAt(0)?.text.toString()) }
    }

    @Test
    fun customSendButtonAppearsWithTextAndClosesAfterSuccessfulWrite() {
        val socket = TestRfcommConnection()
        fixture.connect(socket)
        fixture.awaitConnected()
        val commands = CommandViewModel(fixture.app)
        compose.setContent { CommandScreen(fixture.vm, commands) }
        val send = compose.onNodeWithContentDescription("发送")
        send.assertDoesNotExist()
        compose.onNode(hasSetTextAction()).performTextInput("hello")
        send.performClick()
        await { socket.writtenBytes().isNotEmpty() }
        compose.waitForIdle()
        assertArrayEquals("hello".toByteArray(), socket.writtenBytes())
        send.assertDoesNotExist()
    }

    @Test
    fun quickButton_usesPersistedEndingAndShowsReplyAfterLeavingControlPage() {
        val settings = AppSettingsManager(fixture.app)
        settings.updateAppendCrlf(true)
        settings.updateLineEnding(LineEnding.LF)
        val restored = AppSettingsManager(fixture.app).settings
        assertEquals(LineEnding.LF, restored.lineEnding)
        val socket = TestRfcommConnection()
        fixture.connect(socket)
        fixture.awaitConnected()
        val showLogs = androidx.compose.runtime.mutableStateOf(false)
        compose.setContent {
            if (showLogs.value) {
                LogScreen()
            } else {
                QuickCommandSection(
                    commands = listOf(QuickCommand("测试", "hello")),
                    connected = true,
                    onSend = { fixture.vm.sendCommand(it, restored) },
                    onHold = { fixture.vm.repeatCommand(it, restored) },
                    onEdit = {}
                )
            }
        }
        compose.onNodeWithText("测试").performTouchInput { click() }
        await { fixture.vm.lastSendResult is SendResult.Sent }
        assertArrayEquals("hello\n".toByteArray(), socket.writtenBytes())
        compose.runOnIdle { showLogs.value = true }
        socket.receive("[STM32] hello\r\n".toByteArray())
        await { LogData.logs.any { it.direction == LogDirection.RECEIVED } }
        compose.onNodeWithText("[STM32] hello").assertExists()
    }

    @Test
    fun holdStopsOnReleaseOrDragOutAndEditDoesNotSend() {
        var singles = 0
        var repeats = 0
        var edits = 0
        compose.setContent {
            QuickCommandSection(
                commands = listOf(QuickCommand("LED", "1")),
                connected = true,
                onSend = { singles++ },
                onHold = {
                    while (true) {
                        repeats++
                        delay(it.repeatIntervalMs)
                    }
                },
                onEdit = { edits++ }
            )
        }
        val button = compose.onNodeWithText("LED")
        compose.mainClock.autoAdvance = false
        button.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(850)
        assertTrue(repeats >= 2)
        button.performTouchInput { up() }
        val afterRelease = repeats
        compose.mainClock.advanceTimeBy(300)
        assertEquals(afterRelease, repeats)
        assertEquals(0, singles)

        button.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(850)
        assertTrue(repeats > afterRelease)
        button.performTouchInput { moveTo(Offset(-100f, -100f)) }
        val afterDrag = repeats
        compose.mainClock.advanceTimeBy(300)
        button.performTouchInput { up() }
        assertEquals(afterDrag, repeats)
        assertEquals(0, singles)

        compose.mainClock.autoAdvance = true
        compose.onNodeWithText("编辑").performClick()
        button.performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(1, edits)
            assertEquals(0, singles)
        }
    }
}

private class EchoFixture : AutoCloseable {
    val app: Application = ApplicationProvider.getApplicationContext()
    private val sockets = ArrayDeque<TestRfcommConnection>()
    val requestedUuids = mutableListOf<UUID>()
    private val store = ViewModelStore()
    val vm: ScanViewModel

    init {
        app.getSharedPreferences("transport_config", Context.MODE_PRIVATE).edit().clear().commit()
        LogData.clearLogs()
        val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        @Suppress("DEPRECATION")
        adapter.enable()
        val device = adapter.getRemoteDevice(ADDRESS)
        shadowOf(device).setBondState(BluetoothDevice.BOND_BONDED)
        vm = ScanViewModel(app) { target, uuid ->
            check(target.address == ADDRESS)
            synchronized(sockets) { requestedUuids.add(uuid); sockets.removeFirst() }
        }
        store.put("echo-test", vm)
        shadowOf(app).grantPermissions(*vm.scanPermissions)
        vm.onPermissionResult(true)
    }

    fun connect(socket: TestRfcommConnection, detected: ConnectionType = ConnectionType.CLASSIC) {
        synchronized(sockets) { sockets.addLast(socket) }
        vm.connectDevice(BleDevice("software echo", ADDRESS, -40, deviceType = detected))
    }

    fun awaitConnected() = await { vm.connectionState.phase == ConnectionPhase.CONNECTED }

    override fun close() {
        store.clear()
        shadowOf(Looper.getMainLooper()).idle()
        LogData.clearLogs()
    }
}

private class TestRfcommConnection(
    val connectGate: CountDownLatch = CountDownLatch(0),
    private val inputFailure: IOException? = null,
    private val readFailure: IOException? = null,
    private val flushGate: CountDownLatch? = null,
    private val flushFailure: IOException? = null
) : RfcommConnection {
    override val address = ADDRESS
    val connectStarted = CountDownLatch(1)
    val readStarted = CountDownLatch(1)
    @Volatile var connected = false
    @Volatile var closed = false
    var inputLookups = 0
    var outputLookups = 0
    private val reads = LinkedBlockingQueue<ByteArray>()
    private val written = ByteArrayOutputStream()
    private val inputStream = object : InputStream() {
        override fun available() = 0 // A blocked reader must never rely on available().
        override fun read(): Int = error("Production should use buffered read")
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            readStarted.countDown()
            val bytes = reads.take()
            if (bytes.isEmpty()) {
                readFailure?.let { throw it }
                return -1
            }
            check(bytes.size <= length)
            bytes.copyInto(buffer, offset)
            return bytes.size
        }
    }
    private val outputStream = object : OutputStream() {
        override fun write(value: Int) = synchronized(written) { written.write(value) }
        override fun write(bytes: ByteArray, offset: Int, length: Int) = synchronized(written) {
            check(connected && !closed)
            written.write(bytes, offset, length)
        }
        override fun flush() {
            flushGate?.await(10, TimeUnit.SECONDS)
            flushFailure?.let { throw it }
        }
    }
    override val input: InputStream get() {
        inputLookups++
        inputFailure?.let { throw it }
        return inputStream
    }
    override val output: OutputStream get() { outputLookups++; return outputStream }
    override fun connect() {
        connectStarted.countDown()
        connectGate.await()
        if (closed) throw IOException("Fake socket was closed during connect")
        connected = true
    }
    fun receive(bytes: ByteArray) { reads.put(bytes) }
    fun writtenBytes(): ByteArray = synchronized(written) { written.toByteArray() }
    override fun close() {
        closed = true
        connectGate.countDown()
        reads.offer(byteArrayOf())
    }
}

private fun await(condition: () -> Boolean) {
    val deadline = System.nanoTime() + 5_000_000_000L
    while (System.nanoTime() < deadline) {
        shadowOf(Looper.getMainLooper()).idle()
        if (condition()) return
        Thread.sleep(5)
    }
    fail("Timed out waiting for the software Bluetooth lifecycle")
}

private const val ADDRESS = "12:34:56:78:9A:BC"
