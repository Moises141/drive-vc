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
    private val bluetoothAdapter: BluetoothAdapter? = try { BluetoothAdapter.getDefaultAdapter() } catch (e: Throwable) { null },
    private val staleTimeoutMs: Long = ROOM_STALE_TIMEOUT_MS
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
        if (bluetoothAdapter == null) {
            Log.e(TAG, "BLE scan failed: Bluetooth adapter is unavailable")
            onScanFailed?.invoke(ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED)
            return
        }
        if (!bluetoothAdapter.isEnabled) {
            Log.e(TAG, "BLE scan failed: Bluetooth is turned off")
            onScanFailed?.invoke(ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED)
            return
        }

        scanner = bluetoothAdapter.bluetoothLeScanner
        if (scanner == null) {
            Log.e(TAG, "BLE scan failed: BluetoothLeScanner is null (Bluetooth still starting or BLE central mode unsupported)")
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
                val payload = record.getManufacturerSpecificData(DriveVcConstants.MANUFACTURER_ID)
                    ?: record.getServiceData(serviceUuid)
                    ?: return
                val bleAddress = result.device?.address ?: ""

                val room = RoomAdvertiser.decodeRoomData(
                    data = payload,
                    deviceAddress = bleAddress,
                    rssi = result.rssi
                ) ?: return

                // Prefer Classic MAC embedded in v2 advert for RFCOMM connections
                val connectAddress = room.hostBluetoothAddress.ifEmpty { bleAddress }
                val discovered = recordRoom(
                    room = room,
                    deviceAddress = connectAddress,
                    rssi = result.rssi
                )
                onRoomDiscovered?.invoke(discovered)
            }

            override fun onScanFailed(errorCode: Int) {
                super.onScanFailed(errorCode)
                isScanning = false
                Log.e(TAG, "BLE Scan failed: ${getErrorMessage(errorCode)}")
                onScanFailed?.invoke(errorCode)
            }
        }

        try {
            scanner?.startScan(listOf(filter), settings, scanCallback)
            isScanning = true
            Log.d(TAG, "BLE Scan started successfully filtering by Drive_VC Service UUID")
        } catch (e: Exception) {
            isScanning = false
            Log.e(TAG, "Exception starting BLE scan: ${getErrorMessage(ScanCallback.SCAN_FAILED_INTERNAL_ERROR)}", e)
            onScanFailed?.invoke(ScanCallback.SCAN_FAILED_INTERNAL_ERROR)
        }
    }

    internal fun recordRoom(
        room: Room,
        deviceAddress: String,
        rssi: Int,
        nowMs: Long = System.currentTimeMillis()
    ): DiscoveredRoom {
        val key = room.id.ifEmpty { deviceAddress }
        val discovered = DiscoveredRoom(
            room = room,
            deviceAddress = deviceAddress,
            rssi = rssi,
            lastSeenTimestamp = nowMs
        )
        _discoveredRoomsMap[key] = discovered
        pruneStaleRooms(nowMs)
        return discovered
    }

    fun pruneStaleRooms(nowMs: Long = System.currentTimeMillis()) {
        val iterator = _discoveredRoomsMap.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (nowMs - entry.value.lastSeenTimestamp > staleTimeoutMs) {
                iterator.remove()
            }
        }
        _discoveredRooms.value = _discoveredRoomsMap.values.toList()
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
        const val ROOM_STALE_TIMEOUT_MS = 15_000L
        // ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY (API 33)
        private const val SCAN_FAILED_SCANNING_TOO_FREQUENTLY = 6

        fun getErrorMessage(errorCode: Int): String {
            return when (errorCode) {
                ScanCallback.SCAN_FAILED_ALREADY_STARTED ->
                    "A BLE scan is already running"
                ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED ->
                    "The app could not register for BLE scanning"
                ScanCallback.SCAN_FAILED_INTERNAL_ERROR ->
                    "Internal Bluetooth system error while scanning"
                ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED ->
                    "BLE scanning is unavailable. Bluetooth may be off, still starting, or this device may not support BLE scanning"
                ScanCallback.SCAN_FAILED_OUT_OF_HARDWARE_RESOURCES ->
                    "The device is out of BLE scan resources"
                SCAN_FAILED_SCANNING_TOO_FREQUENTLY ->
                    "BLE scanning started too frequently. Wait a moment and try again"
                else -> "Unknown BLE scan error (code $errorCode)"
            }
        }
    }
}
