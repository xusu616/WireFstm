package com.rD227.bToothFstm.viewmodel

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.rD227.bToothFstm.data.ConnectionType
import com.rD227.bToothFstm.data.UuidField
import com.rD227.bToothFstm.data.UuidUpdateResult
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class ScanViewModelConfigTest {
    private lateinit var application: Application

    @Before
    fun setUp() {
        application = ApplicationProvider.getApplicationContext()
        preferences().edit().clear().commit()
    }

    @After
    fun tearDown() {
        preferences().edit().clear().commit()
    }

    @Test
    @Config(sdk = [33])
    fun coldStart_readsBondsWithoutScanningAndReflectsUnpairing() {
        shadowOf(application).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val adapter = application.getSystemService(BluetoothManager::class.java).adapter
        val device = adapter.getRemoteDevice("00:26:09:01:03:C7")
        shadowOf(device).setName("HC-06")
        shadowOf(device).setType(BluetoothDevice.DEVICE_TYPE_CLASSIC)
        shadowOf(adapter).setBondedDevices(setOf(device))

        val vm = ScanViewModel(application)
        vm.loadPairedDevices()
        assertFalse(vm.isScanning)
        assertTrue(vm.deviceChoices.single().isPaired)
        assertEquals("HC-06", vm.deviceChoices.single().name)
        assertEquals(ConnectionType.CLASSIC, vm.deviceChoices.single().deviceType)

        shadowOf(adapter).setBondedDevices(emptySet())
        vm.loadPairedDevices()
        assertTrue(vm.deviceChoices.isEmpty())
    }

    @Test
    @Config(sdk = [33])
    fun lastScan_survivesRecreationAndMergesWithCurrentBond() {
        val first = ScanViewModel(application)
        shadowOf(application).grantPermissions(*first.scanPermissions)
        val adapter = application.getSystemService(BluetoothManager::class.java).adapter
        @Suppress("DEPRECATION")
        adapter.enable()
        val device = adapter.getRemoteDevice("12:34:56:78:9A:BC")
        shadowOf(device).setName("Sensor")
        shadowOf(device).setType(BluetoothDevice.DEVICE_TYPE_LE)
        first.startScan()
        @Suppress("DEPRECATION")
        shadowOf(adapter.bluetoothLeScanner).scanCallbacks.single().onScanResult(
            ScanSettings.CALLBACK_TYPE_ALL_MATCHES, ScanResult(device, null, -42, 1)
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(device.address, first.devices.single().address)
        first.stopScan()

        val restored = ScanViewModel(application)
        restored.loadPairedDevices()
        val cached = restored.deviceChoices.single()
        assertEquals(device.address, cached.address)
        assertEquals(ConnectionType.BLE, cached.deviceType)
        assertTrue(cached.fromPreviousScan)
        assertFalse(cached.isConnected)
        assertFalse(cached.isPaired)
        assertTrue(restored.devices.isEmpty())

        shadowOf(adapter).setBondedDevices(setOf(device))
        restored.loadPairedDevices()
        assertTrue(restored.deviceChoices.single().isPaired)
        assertFalse(restored.deviceChoices.single().fromPreviousScan)
    }

    @Test
    fun validConfig_isCanonicalizedAndPersists() {
        val first = ScanViewModel(application)
        val service = "12345678-1234-1234-1234-1234567890ab"
        val characteristic = "22345678-1234-1234-1234-1234567890ab"
        val spp = "32345678-1234-1234-1234-1234567890ab"

        val result = first.updateTransportConfig("  $service  ", characteristic, spp)
        val recreated = ScanViewModel(application)

        assertTrue(result is UuidUpdateResult.Success)
        assertEquals(UUID.fromString(service), recreated.transportConfig.bleServiceUuid)
        assertEquals(UUID.fromString(characteristic), recreated.transportConfig.bleCharacteristicUuid)
        assertEquals(UUID.fromString(spp), recreated.transportConfig.sppUuid)
    }

    @Test
    fun invalidConfig_doesNotPartiallyChangeOrPersist() {
        val first = ScanViewModel(application)
        val original = first.transportConfig
        val result = first.updateTransportConfig(
            "12345678-1234-1234-1234-1234567890ab",
            "invalid",
            "32345678-1234-1234-1234-1234567890ab"
        )
        val recreated = ScanViewModel(application)

        assertEquals(UuidField.BLE_CHARACTERISTIC, (result as UuidUpdateResult.Invalid).field)
        assertEquals(original, first.transportConfig)
        assertEquals(original, recreated.transportConfig)
    }

    @Test
    fun corruptStoredField_fallsBackOnlyThatField() {
        val validCharacteristic = "22345678-1234-1234-1234-1234567890ab"
        preferences().edit()
            .putString("ble_service_uuid", "invalid")
            .putString("ble_characteristic_uuid", validCharacteristic)
            .commit()

        val viewModel = ScanViewModel(application)

        assertEquals(
            UUID.fromString("0000FFE0-0000-1000-8000-00805F9B34FB"),
            viewModel.transportConfig.bleServiceUuid
        )
        assertEquals(UUID.fromString(validCharacteristic), viewModel.transportConfig.bleCharacteristicUuid)
    }

    private fun preferences() =
        application.getSharedPreferences("transport_config", Context.MODE_PRIVATE)
}
