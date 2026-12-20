package com.example.drive_vc.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.os.ParcelUuid
import android.util.Log
import com.example.drive_vc.model.Room
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer

class RoomAdvertiser(
    private val bluetoothAdapter: BluetoothAdapter? = try { BluetoothAdapter.getDefaultAdapter() } catch (e: Throwable) { null }
) {

    private var advertiser: BluetoothLeAdvertiser? = null
    private var callback: AdvertiseCallback? = null
    var isAdvertising: Boolean = false
        private set

    @SuppressLint("MissingPermission")
    fun startAdvertising(
        room: Room,
        onSuccess: (() -> Unit)? = null,
        onFailure: ((Int) -> Unit)? = null
    ) {
        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled) {
            onFailure?.invoke(AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED)
            return
        }

        advertiser = bluetoothAdapter.bluetoothLeAdvertiser
        if (advertiser == null) {
            onFailure?.invoke(AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED)
            return
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()

        val serviceUuid = ParcelUuid(DriveVcConstants.SERVICE_UUID)
        val payloadData = encodeRoomData(room)

        // Put only the 16-byte Service UUID in the primary advertisement packet
        // to stay well within the legacy 31-byte BLE limit.
        val advertiseData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(serviceUuid)
            .build()

        // Place the Room metadata payload in the Scan Response packet (also up to 31 bytes)
        val scanResponseData = AdvertiseData.Builder()
            .addServiceData(serviceUuid, payloadData)
            .build()

        callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                super.onStartSuccess(settingsInEffect)
                isAdvertising = true
                Log.d(TAG, "BLE Advertising started successfully for room: ${room.name}")
                onSuccess?.invoke()
            }

            override fun onStartFailure(errorCode: Int) {
                super.onStartFailure(errorCode)
                isAdvertising = false
                Log.e(TAG, "BLE Advertising failed with error code: $errorCode")
                onFailure?.invoke(errorCode)
            }
        }

        advertiser?.startAdvertising(settings, advertiseData, scanResponseData, callback)
    }

    @SuppressLint("MissingPermission")
    fun stopAdvertising() {
        if (isAdvertising && advertiser != null && callback != null) {
            try {
                advertiser?.stopAdvertising(callback)
            } catch (e: Exception) {
                Log.e(TAG, "Error stopping BLE advertising", e)
            }
        }
        isAdvertising = false
        callback = null
    }

    companion object {
        private const val TAG = "RoomAdvertiser"

        fun getErrorMessage(errorCode: Int): String {
            return when (errorCode) {
                AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE -> "Advertising data too large (max 31 bytes exceeded)"
                AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "Too many advertisers already running on device"
                AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED -> "Advertising already active"
                AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR -> "Internal Bluetooth system error"
                AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "BLE advertising not supported on this device or Bluetooth is OFF"
                else -> "Unknown BLE advertising error (code $errorCode)"
            }
        }

        /**
         * Encodes Room metadata into compact byte array suitable for BLE ServiceData.
         * Format:
         * - 1 byte flags: isLocked (bit 0), memberCount (bits 1-4, max 15), maxMembers (bits 5-7)
         * - 4 bytes: room ID hash / prefix
         * - 4 bytes: host ID hash / prefix
         * - Remaining bytes: room name UTF-8 (truncated to max 11 chars to stay under 31B total with 128-bit UUID)
         */
        fun encodeRoomData(room: Room): ByteArray {
            val baos = ByteArrayOutputStream()
            val dos = DataOutputStream(baos)

            val memberCount = room.members.size.coerceIn(0, 15)
            val maxMembers = room.maxMembers.coerceIn(1, 7)
            val isLockedFlag = if (room.isLocked) 1 else 0

            val flags = (isLockedFlag and 0x01) or
                    ((memberCount and 0x0F) shl 1) or
                    ((maxMembers and 0x07) shl 5)

            dos.writeByte(flags)

            val roomIdHash = room.id.hashCode()
            dos.writeInt(roomIdHash)

            val hostIdHash = room.hostId.hashCode()
            dos.writeInt(hostIdHash)

            val nameBytes = room.name.toByteArray(Charsets.UTF_8)
            // Bluetooth LE Scan Response max payload is 31 bytes.
            // Overhead: 18 bytes (16-byte UUID + 2 byte header) + 1 byte flag + 4 bytes roomId + 4 bytes hostId + 1 byte length = 28 bytes.
            // Max allowed name length to strictly fit within 31 bytes is 3 bytes (or 11 bytes if using manufacturer data).
            // We clamp nameBytes to max 11 bytes to guarantee it fits.
            val maxNameLen = 11
            val truncatedName = if (nameBytes.size > maxNameLen) {
                nameBytes.copyOf(maxNameLen)
            } else {
                nameBytes
            }
            dos.writeByte(truncatedName.size)
            dos.write(truncatedName)

            dos.flush()
            return baos.toByteArray()
        }

        fun decodeRoomData(
            data: ByteArray,
            deviceAddress: String = "",
            rssi: Int = 0
        ): Room? {
            if (data.size < 10) return null
            try {
                val buffer = ByteBuffer.wrap(data)
                val flags = buffer.get().toInt() and 0xFF
                val isLocked = (flags and 0x01) != 0
                val memberCount = (flags shr 1) and 0x0F
                val maxMembers = (flags shr 5) and 0x07

                val roomIdHash = buffer.int
                val hostIdHash = buffer.int

                val nameLen = buffer.get().toInt() and 0xFF
                if (buffer.remaining() < nameLen) return null

                val nameBytes = ByteArray(nameLen)
                buffer.get(nameBytes)
                val roomName = String(nameBytes, Charsets.UTF_8)

                return Room(
                    id = "room_$roomIdHash",
                    name = roomName,
                    hostId = "host_$hostIdHash",
                    hostAlias = "Host",
                    hostBluetoothAddress = deviceAddress,
                    isLocked = isLocked,
                    maxMembers = if (maxMembers == 0) 8 else maxMembers,
                    members = emptyList()
                )
            } catch (e: Exception) {
                return null
            }
        }
    }
}
