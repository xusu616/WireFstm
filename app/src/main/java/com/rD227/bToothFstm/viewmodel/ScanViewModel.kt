package com.rD227.bToothFstm.viewmodel

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import com.rD227.bToothFstm.data.ConnectionMode
import com.rD227.bToothFstm.data.DeviceProfile
import com.rD227.bToothFstm.data.STANDARD_SPP_UUID
import com.rD227.bToothFstm.data.matches
import com.rD227.bToothFstm.data.parseTransportUuid
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import android.util.Log
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.rD227.bToothFstm.data.AppSettingsState
import com.rD227.bToothFstm.data.QuickCommand
import com.rD227.bToothFstm.data.ConnectionPhase
import com.rD227.bToothFstm.data.ConnectionType
import com.rD227.bToothFstm.data.ConnectionUiState
import com.rD227.bToothFstm.data.LogDirection
import com.rD227.bToothFstm.data.ScanData.BleDevice
import com.rD227.bToothFstm.data.SendFailureReason
import com.rD227.bToothFstm.data.SendResult
import com.rD227.bToothFstm.data.TransportConfig
import com.rD227.bToothFstm.data.TransportError
import com.rD227.bToothFstm.data.TransportErrorKind
import com.rD227.bToothFstm.util.BleConnectionManager
import com.rD227.bToothFstm.util.ClassicConnectionManager
import com.rD227.bToothFstm.util.AndroidRfcommConnection
import com.rD227.bToothFstm.util.RfcommConnection
import com.rD227.bToothFstm.data.LogData
import com.rD227.bToothFstm.data.PendingSend
import com.rD227.bToothFstm.data.UuidField
import com.rD227.bToothFstm.data.UuidUpdateResult
import com.rD227.bToothFstm.data.frameCommand
import com.rD227.bToothFstm.data.LineEnding
import com.rD227.bToothFstm.data.plainTextPayload
import com.rD227.bToothFstm.data.resolveDeviceType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

@SuppressLint("MissingPermission")
class ScanViewModel @JvmOverloads constructor(
    application: Application,
    classicSocketFactory: (BluetoothDevice, UUID) -> RfcommConnection = { device, uuid ->
        AndroidRfcommConnection(device.createRfcommSocketToServiceRecord(uuid))
    }
) : AndroidViewModel(application) {
    private val tag = ScanViewModel::class.java.simpleName
    private val app = getApplication<Application>()
    private val bluetoothAdapter: BluetoothAdapter? =
        (application.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    private val preferences = application.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    val scanPermissions: Array<String>
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    val hasPermission: Boolean
        get() = scanPermissions.all { app.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    val canConnect: Boolean
        get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    var isScanning by mutableStateOf(false)
        private set

    private val _devices = mutableStateListOf<BleDevice>()
    val devices: List<BleDevice>
        get() = _devices

    var sortByRssi by mutableStateOf(true)
    var filterUnknownDevices by mutableStateOf(false)

    fun getFilteredAndSortedDevices(
        sortRssi: Boolean = sortByRssi,
        filterUnknown: Boolean = filterUnknownDevices
    ): List<BleDevice> {
        var list: List<BleDevice> = _devices.toList()
        if (filterUnknown) {
            list = list.filter { it.name != UNKNOWN_DEVICE_NAME && it.name.isNotBlank() }
        }
        if (sortRssi) {
            list = list.sortedByDescending { it.rssi }
        }
        return list.map(::withSelectedProtocol)
    }

    private val _pairedDevices = mutableStateListOf<BleDevice>()
    val pairedDevices: List<BleDevice>
        get() = _pairedDevices

    private var previousScan by mutableStateOf<List<BleDevice>>(emptyList())
    val deviceChoices by derivedStateOf {
        val live = _devices.filterNot { it.isPaired }
        val known = (_pairedDevices + live + previousScan).distinctBy { it.address }
        known.filter { !filterUnknownDevices || it.isPaired || it.name != UNKNOWN_DEVICE_NAME }
            .map { withSelectedProtocol(it).copy(isConnected = it.address == connectedAddress) }
    }

    var connectionState by mutableStateOf(ConnectionUiState())
        private set

    val connectedAddress: String?
        get() = connectionState.address.takeIf { connectionState.phase == ConnectionPhase.CONNECTED }
    val pairingAddress: String?
        get() = connectionState.address.takeIf { connectionState.phase == ConnectionPhase.PAIRING }
    val connectionType: ConnectionType?
        get() = connectionState.type

    var transportConfig by mutableStateOf(loadTransportConfig())
        private set



    var lastSendResult by mutableStateOf<SendResult?>(null)
        private set

    private var bleScanActive = false
    private var classicScanActive = false
    private var classicReceiverRegistered = false
    private var bondReceiverRegistered = false
    private var scanTimeoutJob: Job? = null

    @Volatile
    private var connectionGeneration = 0L
    val sessionId: Long get() = connectionGeneration
    private var pendingBondAddress: String? = null
    private var pendingBondGeneration = 0L

    private var connectionTimeoutJob: Job? = null
    private var repeatJob: Job? = null
    private var session: TransportSession? = null
    private var linkReceiver: BroadcastReceiver? = null

    private fun onConnected(address: String) {
        connectionTimeoutJob?.cancel()
        connectionTimeoutJob = null
        session?.connectedAt = SystemClock.elapsedRealtime()
        markConnected(address, true)
    }

    private fun transportLog(
        direction: LogDirection, text: String, type: ConnectionType, address: String,
        bytes: ByteArray?, requestId: Long?
    ) {
        val current = session ?: return
        current.record(direction, bytes?.size ?: 0)
        if (direction == LogDirection.RECEIVED && type == ConnectionType.CLASSIC && bytes != null) {
            current.partialRowId = LogData.appendSppFragment(current.partialRowId, address, text, bytes)
        } else {
            LogData.appendLog(direction, text, type, address, bytes, requestId)
        }
    }

    private val pendingSends = linkedMapOf<Long, PendingSend>()
    private val nextSendId = AtomicLong(0L)

    private val bleManager = BleConnectionManager(
        app = app,
        scope = viewModelScope,
        onState = { connectionState = it },
        onConnected = ::onConnected,
        onSendComplete = ::completeSend,
        onLog = ::transportLog,
        onFailed = ::failConnection,
    )

    private val classicManager = ClassicConnectionManager(
        adapter = bluetoothAdapter,
        scope = viewModelScope,
        onState = { connectionState = it },
        onConnected = ::onConnected,
        onSendComplete = ::completeSend,
        onLog = ::transportLog,
        isPending = { requestId -> pendingSends.containsKey(requestId) },
        onFailed = ::failConnection,
        socketFactory = classicSocketFactory,
    )

    init {
        if (bluetoothAdapter == null) {
            Log.e(tag, "BluetoothAdapter not found")
            connectionState = ConnectionUiState(
                phase = ConnectionPhase.ERROR,
                error = TransportError(
                    TransportErrorKind.ADAPTER_UNAVAILABLE,
                    "Bluetooth adapter is unavailable"
                )
            )
        }
    }

    private var profiles by mutableStateOf(buildMap {
        preferences.all.forEach { (key, value) ->
            if (!key.startsWith("mode_")) return@forEach
            val address = key.removePrefix("mode_")
            val mode = ConnectionMode.entries.find { it.name == value } ?: return@forEach
            put(address, DeviceProfile(mode, loadTransportConfig("_$address", transportConfig)))
        }
    })

    fun profileFor(address: String): DeviceProfile =
        profiles[address] ?: DeviceProfile(ConnectionMode.AUTO, transportConfig)

    private fun withSelectedProtocol(device: BleDevice): BleDevice {
        val type = if (connectionState.address == device.address && hasActiveConnection()) {
            connectionState.type
        } else {
            profiles[device.address]?.mode?.type
        }
        return if (type == null) device else device.copy(deviceType = type)
    }

    fun saveProfile(
        address: String, mode: ConnectionMode, protocol: ConnectionType,
        service: String, characteristic: String, spp: String
    ): UuidUpdateResult {
        val original = profileFor(address).config
        val updated = when (protocol) {
            ConnectionType.CLASSIC -> original.copy(
                sppUuid = parseTransportUuid(spp) ?: return UuidUpdateResult.Invalid(UuidField.SPP, spp)
            )
            ConnectionType.BLE -> original.copy(
                bleServiceUuid = parseTransportUuid(service) ?: return UuidUpdateResult.Invalid(UuidField.BLE_SERVICE, service),
                bleCharacteristicUuid = parseTransportUuid(characteristic)
                    ?: return UuidUpdateResult.Invalid(UuidField.BLE_CHARACTERISTIC, characteristic)
            )
        }
        val profile = DeviceProfile(mode, updated)
        profiles = profiles + (address to profile)
        persistConfig(updated, "_$address", mode)
        if (address == connectionState.address) checkActiveConfig(profile)
        return UuidUpdateResult.Success(updated)
    }

    // Preserve existing installations' UUIDs as defaults for devices without a profile.
    fun updateTransportConfig(
        bleServiceText: String, bleCharacteristicText: String, sppText: String
    ): UuidUpdateResult {
        val updated = TransportConfig(
            parseTransportUuid(bleServiceText) ?: return UuidUpdateResult.Invalid(UuidField.BLE_SERVICE, bleServiceText),
            parseTransportUuid(bleCharacteristicText) ?: return UuidUpdateResult.Invalid(UuidField.BLE_CHARACTERISTIC, bleCharacteristicText),
            parseTransportUuid(sppText) ?: return UuidUpdateResult.Invalid(UuidField.SPP, sppText)
        )
        transportConfig = updated
        persistConfig(updated, "", null)
        connectionState.address?.let { checkActiveConfig(profileFor(it)) }
        return UuidUpdateResult.Success(updated)
    }

    private fun persistConfig(config: TransportConfig, suffix: String, mode: ConnectionMode?) {
        preferences.edit {
            if (mode != null) putString("mode$suffix", mode.name)
            putString(KEY_BLE_SERVICE_UUID + suffix, config.bleServiceUuid.toString())
            putString(KEY_BLE_CHARACTERISTIC_UUID + suffix, config.bleCharacteristicUuid.toString())
            putString(KEY_SPP_UUID + suffix, config.sppUuid.toString())
        }
    }

    private fun checkActiveConfig(profile: DeviceProfile) {
        val current = session ?: return
        val type = profile.mode.type ?: current.detectedType
        if (type != current.type || !current.config.matches(profile.config, current.type)) {
            disconnect("CONFIG_CHANGED")
        }
    }

    fun onPermissionResult(granted: Boolean) {
        if (granted) {
            loadPairedDevices()
            startScan()
        } else {
            stopScan()
            if (!canConnect && hasActiveConnection()) {
                failConnection(connectionGeneration, TransportError(
                    TransportErrorKind.PERMISSION_DENIED, "Bluetooth permission denied"
                ))
            } else {
                setIdleError(TransportErrorKind.PERMISSION_DENIED, "Bluetooth scan permission denied")
            }
        }
    }

    fun startScan() {
        if (!hasPermission) {
            setIdleError(TransportErrorKind.PERMISSION_DENIED, "Bluetooth permission is required")
            return
        }
        val adapter = bluetoothAdapter
        if (adapter == null) {
            setIdleError(TransportErrorKind.ADAPTER_UNAVAILABLE, "Bluetooth adapter is unavailable")
            return
        }
        val adapterEnabled = isAdapterEnabled(adapter) ?: return
        if (!adapterEnabled) {
            setIdleError(TransportErrorKind.ADAPTER_UNAVAILABLE, "Bluetooth adapter is disabled")
            return
        }

        stopScan()
        _devices.clear()
        var started = false

        try {
            val scanner = adapter.bluetoothLeScanner
            if (scanner != null) {
                val settings = ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build()
                scanner.startScan(null, settings, leScanCallback)
                bleScanActive = true
                started = true
            }
        } catch (error: SecurityException) {
            setIdleError(TransportErrorKind.SECURITY_ERROR, error.message ?: "BLE scan permission denied")
        } catch (error: IllegalStateException) {
            setIdleError(TransportErrorKind.SCAN_FAILED, error.message ?: "BLE scan could not start")
        }

        try {
            registerClassicReceiver()
            classicScanActive = adapter.startDiscovery()
            started = classicScanActive || started
            if (!classicScanActive) unregisterClassicReceiver()
        } catch (error: SecurityException) {
            classicScanActive = false
            unregisterClassicReceiver()
            setIdleError(TransportErrorKind.SECURITY_ERROR, error.message ?: "Classic scan permission denied")
        }

        updateScanningState()
        if (started) {
            scanTimeoutJob = viewModelScope.launch(Dispatchers.Main.immediate) {
                delay(SCAN_TIMEOUT_MS)
                stopScan()
            }
        } else {
            setIdleError(TransportErrorKind.SCAN_FAILED, "No Bluetooth scan could be started")
        }
    }

    fun stopScan() {
        scanTimeoutJob?.cancel()
        scanTimeoutJob = null
        val adapter = bluetoothAdapter
        if (bleScanActive) {
            try {
                adapter?.bluetoothLeScanner?.stopScan(leScanCallback)
            } catch (error: SecurityException) {
                setIdleError(TransportErrorKind.SECURITY_ERROR, error.message ?: "Could not stop BLE scan")
            } catch (_: IllegalStateException) {
                // The adapter may have been disabled while scanning.
            }
        }
        if (classicScanActive) {
            try {
                adapter?.cancelDiscovery()
            } catch (error: SecurityException) {
                setIdleError(TransportErrorKind.SECURITY_ERROR, error.message ?: "Could not stop Classic scan")
            }
        }
        bleScanActive = false
        classicScanActive = false
        unregisterClassicReceiver()
        updateScanningState()
    }

    fun connectDevice(device: BleDevice) {
        if (!canConnect) {
            setIdleError(TransportErrorKind.PERMISSION_DENIED, "Bluetooth permission is required")
            return
        }
        val adapter = bluetoothAdapter
        if (adapter == null) {
            setIdleError(TransportErrorKind.ADAPTER_UNAVAILABLE, "Bluetooth adapter is unavailable")
            return
        }
        val adapterEnabled = isAdapterEnabled(adapter) ?: return
        if (!adapterEnabled) {
            setIdleError(TransportErrorKind.ADAPTER_UNAVAILABLE, "Bluetooth adapter is disabled")
            return
        }

        val remoteDevice = try {
            adapter.getRemoteDevice(device.address)
        } catch (error: IllegalArgumentException) {
            setIdleError(TransportErrorKind.INVALID_DEVICE, "Invalid Bluetooth address: ${device.address}")
            return
        } catch (error: SecurityException) {
            setIdleError(TransportErrorKind.SECURITY_ERROR, error.message ?: "Cannot access Bluetooth device")
            return
        }

        stopScan()
        val profile = profileFor(device.address)
        val detected = _devices.firstOrNull { it.address == device.address }?.deviceType
            ?: _pairedDevices.firstOrNull { it.address == device.address }?.deviceType
            ?: previousScan.firstOrNull { it.address == device.address }?.deviceType
            ?: device.deviceType
        val type = profile.mode.type ?: detected
        if (session?.address == device.address && session?.type == type) return
        val generation = beginConnection(device.address, type, detected, profile.config)
        // A callback for a cancelled send can synchronously choose a different device.
        if (generation != connectionGeneration) return

        if (type == ConnectionType.BLE) {
            bleManager.connect(remoteDevice, generation, profile.config)
            return
        }

        try {
            when (remoteDevice.bondState) {
                BluetoothDevice.BOND_BONDED -> connectClassic(remoteDevice, generation)
                BluetoothDevice.BOND_BONDING -> waitForClassicBond(remoteDevice, generation)
                else -> {
                    waitForClassicBond(remoteDevice, generation)
                    if (!remoteDevice.createBond()) {
                        failConnection(
                            generation,
                            TransportError(TransportErrorKind.PAIRING_FAILED, "Pairing could not be started")
                        )
                    }
                }
            }
        } catch (error: SecurityException) {
            failConnection(
                generation,
                TransportError(TransportErrorKind.SECURITY_ERROR, error.message ?: "Pairing permission denied")
            )
        }
    }

    fun disconnectDevice() = disconnect("USER_DISCONNECT")

    private fun disconnect(reason: String) {
        if (!hasActiveConnection() && pendingSends.isEmpty()) {
            if (connectionState.phase == ConnectionPhase.ERROR) {
                connectionState = ConnectionUiState()
            }
            return
        }
        val oldAddress = connectionState.address
        val oldType = connectionState.type
        connectionState = ConnectionUiState(ConnectionPhase.DISCONNECTING, oldAddress, oldType)
        connectionGeneration++
        closeTransportResources(reason)
        markConnected(oldAddress, false)
        connectionState = ConnectionUiState()
        failAllPending(SendFailureReason.DISCONNECTED, "Transport disconnected")
    }

    fun loadPairedDevices() {
        if (!canConnect) {
            _pairedDevices.clear()
            previousScan = emptyList()
            return
        }
        previousScan = if (hasPermission) readScanResults() else emptyList()
        val adapter = bluetoothAdapter ?: run {
            setIdleError(TransportErrorKind.ADAPTER_UNAVAILABLE, "Bluetooth adapter is unavailable")
            return
        }
        val bonded = try {
            adapter.bondedDevices
        } catch (error: SecurityException) {
            setIdleError(TransportErrorKind.SECURITY_ERROR, error.message ?: "Cannot read paired devices")
            return
        }
        val discoveredByAddress = (previousScan + _devices).associateBy { it.address }
        _pairedDevices.clear()
        bonded.sortedBy { it.address }.forEach { btDevice ->
            val discovered = discoveredByAddress[btDevice.address]
            val type = safeResolvedType(btDevice, discovered?.deviceType)
            _pairedDevices.add(
                BleDevice(
                    name = safeDeviceName(btDevice).takeUnless { it == UNKNOWN_DEVICE_NAME }
                        ?: discovered?.name ?: UNKNOWN_DEVICE_NAME,
                    address = btDevice.address,
                    rssi = discovered?.rssi ?: DEFAULT_RSSI,
                    isConnected = btDevice.address == connectedAddress,
                    isPaired = true,
                    deviceType = type
                )
            )
        }
    }

    // Android owns bond state. Only remember scan results that aren't already paired.
    private fun saveScanResults() {
        if (_devices.isEmpty()) return
        val snapshot = JSONArray()
        for (device in _devices) {
            if (device.isPaired) continue
            snapshot.put(JSONObject().apply {
                put("address", device.address)
                put("name", device.name)
                put("type", device.deviceType.name)
            })
        }
        preferences.edit { putString(KEY_PREVIOUS_SCAN, snapshot.toString()) }
    }

    private fun readScanResults(): List<BleDevice> {
        val saved = preferences.getString(KEY_PREVIOUS_SCAN, null) ?: return emptyList()
        val snapshot = try {
            JSONArray(saved)
        } catch (error: JSONException) {
            Log.w(tag, "Invalid scan cache, discarding it", error)
            preferences.edit { remove(KEY_PREVIOUS_SCAN) }
            return emptyList()
        }
        return buildList {
            for (index in 0 until snapshot.length()) {
                val entry = snapshot.optJSONObject(index) ?: continue
                val address = entry.optString("address")
                if (!BluetoothAdapter.checkBluetoothAddress(address)) continue
                val type = ConnectionType.entries.find { it.name == entry.optString("type") } ?: continue
                add(BleDevice(
                    name = entry.optString("name").ifBlank { UNKNOWN_DEVICE_NAME },
                    address = address,
                    rssi = DEFAULT_RSSI,
                    deviceType = type,
                    fromPreviousScan = true
                ))
            }
        }
    }

    fun sendCommand(
        text: String,
        addChecksum: Boolean = false,
        appendCrlf: Boolean = true,
        hexMode: Boolean = false,
        onComplete: (SendResult) -> Unit = {}
    ): Long = sendPayload(text, frameCommand(text, addChecksum, appendCrlf, hexMode), onComplete)

    fun sendCommand(
        text: String,
        settings: AppSettingsState,
        onComplete: (SendResult) -> Unit = {}
    ): Long {
        val payload = frameCommand(text, settings.autoChecksum, settings.lineEnding, settings.hexMode)
        return sendPayload(text, payload, onComplete)
    }

    suspend fun repeatCommand(command: QuickCommand, settings: AppSettingsState) = coroutineScope {
        if (repeatJob?.isActive == true) return@coroutineScope
        val job = checkNotNull(coroutineContext[Job])
        repeatJob = job
        val generation = connectionGeneration
        try {
            while (isActive && generation == connectionGeneration && connectedAddress != null) {
                // Never queue a held command behind another write: it may outlive the press.
                if (pendingSends.isNotEmpty()) {
                    delay(command.repeatIntervalMs)
                    continue
                }
                val result = CompletableDeferred<SendResult>()
                sendCommand(command.command, settings) { result.complete(it) }
                delay(command.repeatIntervalMs)
                if (result.await() is SendResult.Failed) break
            }
        } finally {
            if (repeatJob === job) repeatJob = null
        }
    }

    /** One-shot echo test: deliberately bypasses HEX/checksum/business framing settings. */
    fun sendPlainText(text: String, lineEnding: LineEnding, onComplete: (SendResult) -> Unit = {}): Long =
        sendPayload(text, plainTextPayload(text, lineEnding), onComplete)

    private fun sendPayload(
        text: String,
        payload: ByteArray,
        onComplete: (SendResult) -> Unit
    ): Long {
        val generation = connectionGeneration
        val requestId = nextSendId.incrementAndGet()
        if (text.isBlank()) {
            dispatchImmediateResult(
                SendResult.Failed(requestId, SendFailureReason.EMPTY_COMMAND, "Command must not be blank"),
                onComplete
            )
            return requestId
        }

        if (payload.size > MAX_COMMAND_PAYLOAD_BYTES) {
            dispatchImmediateResult(
                SendResult.Failed(
                    requestId,
                    SendFailureReason.COMMAND_TOO_LARGE,
                    "Framed command exceeds $MAX_COMMAND_PAYLOAD_BYTES bytes"
                ),
                onComplete
            )
            return requestId
        }

        viewModelScope.launch(Dispatchers.Main.immediate) {
            if (generation != connectionGeneration) {
                onComplete(SendResult.Failed(requestId, SendFailureReason.DISCONNECTED, "Session changed"))
                return@launch
            }
            val current = connectionState
            if (current.type != null && current.address != null) {
                LogData.appendLog(LogDirection.REQUEST, payload.toString(Charsets.UTF_8),
                    current.type, current.address, payload, requestId)
            }
            if (current.phase != ConnectionPhase.CONNECTED || current.address == null || current.type == null) {
                dispatchImmediateResult(
                    SendResult.Failed(
                        requestId,
                        SendFailureReason.NOT_CONNECTED,
                        "No transport is connected"
                    ),
                    onComplete
                )
                return@launch
            }
            if (pendingSends.size >= MAX_PENDING_SENDS) {
                dispatchImmediateResult(
                    SendResult.Failed(
                        requestId,
                        SendFailureReason.QUEUE_FULL,
                        "Send queue is full"
                    ),
                    onComplete
                )
                return@launch
            }

            val pending = PendingSend(
                requestId = requestId,
                text = text,
                payload = payload,
                type = current.type,
                address = current.address,
                onComplete = onComplete
            )
            pendingSends[requestId] = pending
            when (pending.type) {
                ConnectionType.BLE -> bleManager.enqueue(pending, connectionGeneration)
                ConnectionType.CLASSIC -> classicManager.enqueue(pending, connectionGeneration)
            }
        }
        return requestId
    }

    fun consumeLastSendResult(requestId: Long) {
        if (lastSendResult?.requestId == requestId) lastSendResult = null
    }


    private val leScanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            viewModelScope.launch(Dispatchers.Main.immediate) {
                if (bleScanActive) upsertDevice(result.device, result.rssi, ConnectionType.BLE)
            }
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            val copies = results.toList()
            viewModelScope.launch(Dispatchers.Main.immediate) {
                if (bleScanActive) {
                    copies.forEach { upsertDevice(it.device, it.rssi, ConnectionType.BLE) }
                }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            viewModelScope.launch(Dispatchers.Main.immediate) {
                bleScanActive = false
                updateScanningState()
                setIdleError(TransportErrorKind.SCAN_FAILED, "BLE scan failed ($errorCode)")
            }
        }
    }

    private val classicReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothDevice.ACTION_FOUND -> {
                    val device = intent.bluetoothDeviceExtra() ?: return
                    val rssi = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE).toInt()
                    upsertDevice(device, rssi, ConnectionType.CLASSIC)
                }
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                    classicScanActive = false
                    unregisterClassicReceiver()
                    updateScanningState()
                }
            }
        }
    }

    private val bondReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
            val device = intent.bluetoothDeviceExtra() ?: return
            val pendingAddress = pendingBondAddress ?: run {
                unregisterBondReceiver()
                return
            }
            val generation = pendingBondGeneration
            if (
                device.address != pendingAddress ||
                generation != connectionGeneration ||
                connectionState.type != ConnectionType.CLASSIC
            ) return

            when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)) {
                BluetoothDevice.BOND_BONDED -> {
                    pendingBondAddress = null
                    unregisterBondReceiver()
                    upsertDevice(device, rssiFor(device.address), ConnectionType.CLASSIC)
                    loadPairedDevices()
                    connectClassic(device, generation)
                }
                BluetoothDevice.BOND_NONE -> {
                    pendingBondAddress = null
                    unregisterBondReceiver()
                    failConnection(
                        generation,
                        TransportError(TransportErrorKind.PAIRING_FAILED, "Pairing failed or was cancelled")
                    )
                }
            }
        }
    }

    private fun waitForClassicBond(device: BluetoothDevice, generation: Long) {
        pendingBondAddress = device.address
        pendingBondGeneration = generation
        registerBondReceiver()
        connectionState = ConnectionUiState(
            ConnectionPhase.PAIRING,
            device.address,
            ConnectionType.CLASSIC
        )
    }

    private fun connectClassic(device: BluetoothDevice, generation: Long) {
        if (generation != connectionGeneration) return
        pendingBondAddress = null
        pendingBondGeneration = 0L
        unregisterBondReceiver()
        // On Android 12+ a paired device can be connected with CONNECT alone,
        // but cancelling discovery requires the separate SCAN permission.
        classicManager.connect(
            device, generation, checkNotNull(session).config.sppUuid,
            cancelDiscovery = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || hasPermission
        )
    }

    private fun beginConnection(
        address: String, type: ConnectionType, detected: ConnectionType, config: TransportConfig
    ): Long {
        val previousAddress = connectionState.address
        connectionGeneration++
        closeTransportResources("SUPERSEDED")
        markConnected(previousAddress, false)
        connectionState = ConnectionUiState(ConnectionPhase.CONNECTING, address, type)
        val generation = connectionGeneration
        session = TransportSession(generation, address, type, detected, config)
        observeLink(generation, address, type)
        connectionTimeoutJob = viewModelScope.launch(Dispatchers.Main.immediate) {
            delay(CONNECTION_TIMEOUT_MS)
            if (generation == connectionGeneration && connectionState.phase != ConnectionPhase.CONNECTED) {
                failConnection(
                    generation,
                    TransportError(TransportErrorKind.SETUP_TIMEOUT, "Connection timed out")
                )
            }
        }
        failAllPending(SendFailureReason.DISCONNECTED, "Superseded by a new connection")
        return generation
    }

    private fun failConnection(generation: Long, error: TransportError) {
        if (generation != connectionGeneration) return
        val address = connectionState.address
        val type = connectionState.type
        Log.e(tag, "${type} $address session=$generation ${error.kind}: ${error.message}", error.cause)
        if (address != null && type != null) {
            LogData.appendLog(LogDirection.EVENT,
                "ERROR session=$generation ${error.kind}: ${error.message}" +
                    (error.cause?.let { "\n${it.stackTraceToString()}" } ?: ""), type, address)
        }
        connectionGeneration++
        val reason = when {
            error.kind == TransportErrorKind.IO_ERROR -> "READ_ERROR"
            error.kind == TransportErrorKind.ADAPTER_UNAVAILABLE -> "SYSTEM_BLUETOOTH_OFF"
            else -> error.kind.name
        }
        closeTransportResources(reason, error.cause)
        val failureReason = when (error.kind) {
            TransportErrorKind.SECURITY_ERROR -> SendFailureReason.SECURITY_ERROR
            TransportErrorKind.WRITE_TIMEOUT -> SendFailureReason.TIMEOUT
            TransportErrorKind.WRITE_FAILED -> SendFailureReason.WRITE_FAILED
            else -> SendFailureReason.DISCONNECTED
        }
        markConnected(address, false)
        connectionState = ConnectionUiState(ConnectionPhase.ERROR, address, type, error)
        failAllPending(failureReason, error.message)
    }

    private fun observeLink(generation: Long, address: String, type: ConnectionType) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (connectionGeneration != generation) return
                when (intent.action) {
                    BluetoothAdapter.ACTION_STATE_CHANGED -> {
                        val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                        if (state == BluetoothAdapter.STATE_OFF || state == BluetoothAdapter.STATE_TURNING_OFF) {
                            failConnection(generation, TransportError(
                                TransportErrorKind.ADAPTER_UNAVAILABLE, "SYSTEM_BLUETOOTH_OFF state=$state"
                            ))
                        }
                    }
                    BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                        if (intent.bluetoothDeviceExtra()?.address != address) return
                        // ACL broadcasts have no socket ID. A delayed event must never close a new socket.
                        LogData.appendLog(LogDirection.EVENT, "SYSTEM_ACL_DISCONNECTED session=$generation", type, address)
                    }
                }
            }
        }
        app.registerReceiver(receiver, IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        })
        linkReceiver = receiver
    }

    private fun closeTransportResources(reason: String, cause: Throwable? = null) {
        repeatJob?.cancel()
        repeatJob = null
        linkReceiver?.let { app.unregisterReceiver(it) }
        linkReceiver = null
        session?.let { current ->
            val tail = if (current.type == ConnectionType.BLE) bleManager.takeTail() else classicManager.takeTail()
            if (tail.isNotEmpty()) LogData.appendLog(LogDirection.RECEIVED, tail, current.type, current.address)
            LogData.appendLog(LogDirection.EVENT, current.summary(reason, cause), current.type, current.address)
        }
        connectionTimeoutJob?.cancel()
        connectionTimeoutJob = null
        bleManager.close(disconnectGatt = true)
        classicManager.close()
        session = null

        pendingBondAddress = null
        pendingBondGeneration = 0L
        unregisterBondReceiver()
    }

    private fun completeSend(pending: PendingSend, result: SendResult) {
        if (pendingSends.remove(pending.requestId) == null) return
        logSendFailure(result)
        lastSendResult = result
        runCatching { pending.onComplete(result) }
    }

    private fun dispatchImmediateResult(result: SendResult, callback: (SendResult) -> Unit) {
        viewModelScope.launch(Dispatchers.Main.immediate) {
            logSendFailure(result)
            lastSendResult = result
            runCatching { callback(result) }
        }
    }

    private fun logSendFailure(result: SendResult) {
        if (result !is SendResult.Failed) return
        val state = connectionState
        val message = "SEND_REJECTED request=${result.requestId} ${result.reason}: ${result.message}"
        Log.w(tag, message)
        if (state.type != null && state.address != null) {
            LogData.appendLog(LogDirection.EVENT, message, state.type, state.address, requestId = result.requestId)
        }
    }

    private fun failAllPending(reason: SendFailureReason, message: String) {
        val pending = pendingSends.values.toList()
        pendingSends.clear()
        pending.lastOrNull()?.let { lastSendResult = SendResult.Failed(it.requestId, reason, message) }
        pending.forEach { request ->
            runCatching { request.onComplete(SendResult.Failed(request.requestId, reason, message)) }
        }
    }



    private fun upsertDevice(device: BluetoothDevice, rssi: Int, scanSource: ConnectionType) {
        val address = try {
            device.address
        } catch (_: SecurityException) {
            return
        }
        val existingIndex = _devices.indexOfFirst { it.address == address }
        val existing = _devices.getOrNull(existingIndex)
        val resolvedType = safeResolvedType(device, existing?.deviceType, scanSource)
        val isPaired = try {
            device.bondState == BluetoothDevice.BOND_BONDED
        } catch (_: SecurityException) {
            existing?.isPaired ?: false
        }
        val updated = BleDevice(
            name = safeDeviceName(device).takeUnless { it == UNKNOWN_DEVICE_NAME }
                ?: existing?.name
                ?: UNKNOWN_DEVICE_NAME,
            address = address,
            rssi = rssi,
            isConnected = address == connectedAddress,
            isPaired = isPaired,
            deviceType = resolvedType
        )
        if (existingIndex < 0 || existing == null) {
            if (_devices.size < MAX_DISCOVERED_DEVICES) _devices.add(updated)
            return
        }
        val materiallyChanged =
            existing.name != updated.name ||
                existing.deviceType != updated.deviceType ||
                existing.isPaired != updated.isPaired ||
                existing.isConnected != updated.isConnected ||
                kotlin.math.abs(existing.rssi - updated.rssi) >= MIN_RSSI_CHANGE_DBM
        if (materiallyChanged) _devices[existingIndex] = updated
    }

    private fun safeResolvedType(
        device: BluetoothDevice,
        discoveredType: ConnectionType?,
        scanSource: ConnectionType? = null
    ): ConnectionType = try {
        resolveDeviceType(device.type, discoveredType, scanSource)
    } catch (_: SecurityException) {
        discoveredType ?: scanSource ?: ConnectionType.CLASSIC
    }

    private fun safeDeviceName(device: BluetoothDevice): String = try {
        device.name?.takeIf { it.isNotBlank() } ?: UNKNOWN_DEVICE_NAME
    } catch (_: SecurityException) {
        UNKNOWN_DEVICE_NAME
    }

    private fun rssiFor(address: String): Int =
        _devices.firstOrNull { it.address == address }?.rssi ?: DEFAULT_RSSI

    private fun markConnected(address: String?, connected: Boolean) {
        if (address == null) return
        val deviceIndex = _devices.indexOfFirst { it.address == address }
        if (deviceIndex >= 0) _devices[deviceIndex] = _devices[deviceIndex].copy(isConnected = connected)
        val pairedIndex = _pairedDevices.indexOfFirst { it.address == address }
        if (pairedIndex >= 0) {
            _pairedDevices[pairedIndex] = _pairedDevices[pairedIndex].copy(isConnected = connected)
        }
    }

    private fun hasActiveConnection(): Boolean =
        connectionState.phase !in setOf(ConnectionPhase.DISCONNECTED, ConnectionPhase.ERROR) ||
            bleManager.hasGatt() || classicManager.hasSocket() || pendingBondAddress != null

    private fun setIdleError(kind: TransportErrorKind, message: String) {
        if (!hasActiveConnection()) {
            connectionState = ConnectionUiState(
                ConnectionPhase.ERROR,
                error = TransportError(kind, message)
            )
        }
    }

    private fun isAdapterEnabled(adapter: BluetoothAdapter): Boolean? = try {
        adapter.isEnabled
    } catch (error: SecurityException) {
        setIdleError(
            TransportErrorKind.SECURITY_ERROR,
            error.message ?: "Cannot access Bluetooth adapter state"
        )
        null
    }

    private fun updateScanningState() {
        if (isScanning && !bleScanActive && !classicScanActive) saveScanResults()
        isScanning = bleScanActive || classicScanActive
    }

    private fun stopScanForClear() {
        scanTimeoutJob?.cancel()
        scanTimeoutJob = null
        try {
            if (bleScanActive) bluetoothAdapter?.bluetoothLeScanner?.stopScan(leScanCallback)
        } catch (_: SecurityException) {
            // Cleanup must continue even if permission was revoked.
        } catch (_: IllegalStateException) {
            // The adapter may already be disabled.
        }
        try {
            if (classicScanActive) bluetoothAdapter?.cancelDiscovery()
        } catch (_: SecurityException) {
            // Cleanup must continue even if permission was revoked.
        }
        bleScanActive = false
        classicScanActive = false
        updateScanningState()
    }

    private fun registerClassicReceiver() {
        if (classicReceiverRegistered) return
        app.registerReceiver(
            classicReceiver,
            IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_FOUND)
                addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            }
        )
        classicReceiverRegistered = true
    }

    private fun registerBondReceiver() {
        if (bondReceiverRegistered) return
        app.registerReceiver(
            bondReceiver,
            IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        )
        bondReceiverRegistered = true
    }

    private fun unregisterClassicReceiver() {
        if (!classicReceiverRegistered) return
        try {
            app.unregisterReceiver(classicReceiver)
        } catch (_: IllegalArgumentException) {
            // Already unregistered by the platform.
        }
        classicReceiverRegistered = false
    }

    private fun unregisterBondReceiver() {
        if (!bondReceiverRegistered) return
        try {
            app.unregisterReceiver(bondReceiver)
        } catch (_: IllegalArgumentException) {
            // Already unregistered by the platform.
        }
        bondReceiverRegistered = false
    }

    private fun loadTransportConfig(suffix: String = "", defaults: TransportConfig? = null) = TransportConfig(
        parseTransportUuid(preferences.getString(KEY_BLE_SERVICE_UUID + suffix, null))
            ?: defaults?.bleServiceUuid ?: DEFAULT_BLE_SERVICE_UUID,
        parseTransportUuid(preferences.getString(KEY_BLE_CHARACTERISTIC_UUID + suffix, null))
            ?: defaults?.bleCharacteristicUuid ?: DEFAULT_BLE_CHARACTERISTIC_UUID,
        parseTransportUuid(preferences.getString(KEY_SPP_UUID + suffix, null))
            ?: defaults?.sppUuid ?: STANDARD_SPP_UUID
    )

    private fun Intent.bluetoothDeviceExtra(): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }

    override fun onCleared() {
        connectionGeneration++
        stopScanForClear()
        closeTransportResources("VIEW_MODEL_CLEARED")
        failAllPending(SendFailureReason.DISCONNECTED, "ViewModel cleared")
        unregisterClassicReceiver()
        unregisterBondReceiver()
        super.onCleared()
    }

    private companion object {
        const val PREFERENCES_NAME = "transport_config"
        const val KEY_PREVIOUS_SCAN = "previous_scan"
        const val KEY_BLE_SERVICE_UUID = "ble_service_uuid"
        const val KEY_BLE_CHARACTERISTIC_UUID = "ble_characteristic_uuid"
        const val KEY_SPP_UUID = "spp_uuid"
        const val UNKNOWN_DEVICE_NAME = "未知设备"
        const val DEFAULT_RSSI = -80
        const val SCAN_TIMEOUT_MS = 15_000L
        const val CONNECTION_TIMEOUT_MS = 15_000L
        const val MAX_COMMAND_PAYLOAD_BYTES = 4096
        const val MAX_PENDING_SENDS = 32
        const val MAX_DISCOVERED_DEVICES = 100
        const val MIN_RSSI_CHANGE_DBM = 3


        val DEFAULT_BLE_SERVICE_UUID: UUID =
            UUID.fromString("0000FFE0-0000-1000-8000-00805F9B34FB")
        val DEFAULT_BLE_CHARACTERISTIC_UUID: UUID =
            UUID.fromString("0000FFE1-0000-1000-8000-00805F9B34FB")
    }
}
