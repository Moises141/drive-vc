package com.example.drive_vc.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.os.ParcelUuid
import android.util.Log
import com.example.drive_vc.model.Room
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

data class DiscoveredRoom(
    val room: Room,
    val deviceAddress: String,
    val rssi: Int,
    val lastSeenTimestamp: Long = System.currentTimeMillis()
)

class RoomScanner(
    private val bluetoothAdapter: BluetoothAdapter? = try { BluetoothAdapter.getDefaultAdapter() } catch (e: Throwable) { null }
) {

    private var scanner: BluetoothLeScanner? = null
    private var scanCallback: ScanCallback? = null

    private val _discoveredRoomsMap = ConcurrentHashMap<String, DiscoveredRoom>()
    private val _discoveredRooms = MutableStateFlow<List<DiscoveredRoom>>(emptyList())
    val discoveredRooms: StateFlow<List<DiscoveredRoom>> = _discoveredRooms.asStateFlow()

    var isScanning: Boolean = false
        private set

    @SuppressLint("MissingPermission")
    fun startScan(
        lowPower: Boolean = false,
        onRoomDiscovered: ((DiscoveredRoom) -> Unit)? = null,
        onScanFailed: ((Int) -> Unit)? = null
    ) {
        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled) {
            onScanFailed?.invoke(ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED)
            return
        }

        scanner = bluetoothAdapter.bluetoothLeScanner
        if (scanner == null) {
            onScanFailed?.invoke(ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED)
            return
        }

        val serviceUuid = ParcelUuid(DriveVcConstants.SERVICE_UUID)
        val filter = ScanFilter.Builder()
            .setServiceUuid(serviceUuid)
            .build()

        val scanMode = if (lowPower) {
            ScanSettings.SCAN_MODE_LOW_POWER
        } else {
            ScanSettings.SCAN_MODE_LOW_LATENCY
        }

        val settings = ScanSettings.Builder()
            .setScanMode(scanMode)
            .build()

        scanCallback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                super.onScanResult(callbackType, result)
                if (result == null) return

                val record = result.scanRecord ?: return
                val serviceData = record.getServiceData(serviceUuid) ?: return
                val deviceAddress = result.device?.address ?: ""

                val room = RoomAdvertiser.decodeRoomData(
                    data = serviceData,
                    deviceAddress = deviceAddress,
                    rssi = result.rssi
                ) ?: return

                val discovered = DiscoveredRoom(
                    room = room,
                    deviceAddress = deviceAddress,
                    rssi = result.rssi
                )

                _discoveredRoomsMap[deviceAddress] = discovered
                _discoveredRooms.value = _discoveredRoomsMap.values.toList()
                onRoomDiscovered?.invoke(discovered)
            }

            override fun onScanFailed(errorCode: Int) {
                super.onScanFailed(errorCode)
                isScanning = false
                Log.e(TAG, "BLE Scan failed with error code: $errorCode")
                onScanFailed?.invoke(errorCode)
            }
        }

        try {
            scanner?.startScan(listOf(filter), settings, scanCallback)
            isScanning = true
            Log.d(TAG, "BLE Scan started successfully filtering by Drive_VC Service UUID")
        } catch (e: Exception) {
            isScanning = false
            Log.e(TAG, "Exception starting BLE scan", e)
            onScanFailed?.invoke(ScanCallback.SCAN_FAILED_INTERNAL_ERROR)
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        if (isScanning && scanner != null && scanCallback != null) {
            try {
                scanner?.stopScan(scanCallback)
            } catch (e: Exception) {
                Log.e(TAG, "Error stopping BLE scan", e)
            }
        }
        isScanning = false
        scanCallback = null
    }

    fun clearDiscoveredRooms() {
        _discoveredRoomsMap.clear()
        _discoveredRooms.value = emptyList()
    }

    companion object {
        private const val TAG = "RoomScanner"
    }
}
