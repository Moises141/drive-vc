package com.example.drive_vc.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.os.ParcelUuid
import android.util.Log
import com.example.drive_vc.model.Member
import com.example.drive_vc.model.Room
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer

class RoomAdvertiser(
    private val bluetoothAdapter: BluetoothAdapter? = try { BluetoothAdapter.getDefaultAdapter() } catch (e: Throwable) { null },
    private val context: android.content.Context? = null
) {

    private var advertiser: BluetoothLeAdvertiser? = null
    private var callback: AdvertiseCallback? = null
    private var lastOnSuccess: (() -> Unit)? = null
    private var lastOnFailure: ((Int) -> Unit)? = null
    var isAdvertising: Boolean = false
        private set

    @SuppressLint("MissingPermission", "HardwareIds")
    fun startAdvertising(
        room: Room,
        onSuccess: (() -> Unit)? = null,
        onFailure: ((Int) -> Unit)? = null
    ) {
        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            onFailure?.invoke(AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED)
            return
        }

        advertiser = adapter.bluetoothLeAdvertiser
        if (advertiser == null) {
            onFailure?.invoke(AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED)
            return
        }

        lastOnSuccess = onSuccess
        lastOnFailure = onFailure

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()

        val serviceUuid = ParcelUuid(DriveVcConstants.SERVICE_UUID)
        val classicMac = ClassicMacResolver.normalize(room.hostBluetoothAddress)
            ?: ClassicMacResolver.resolve(adapter, context)
        val advertiseRoom = room.copy(
            hostBluetoothAddress = classicMac.orEmpty(),
            l2capPsm = room.l2capPsm.coerceIn(0, 0xFFFF)
        )
        val mfgPayload = encodeRoomData(advertiseRoom, classicMac = classicMac)

        // Primary advert holds only the Service UUID so it stays well within 31 bytes.
        // Note: DriveVcConstants.SERVICE_UUID compresses to 2 bytes (SIG base UUID range).
        // Switching to a random 128-bit UUID still fits here (21 bytes total with Flags).
        val advertiseData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(serviceUuid)
            .build()

        // Scan response (max 31 bytes): 4 bytes Manufacturer Data overhead + up to 27 bytes payload.
        val scanResponseData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addManufacturerData(DriveVcConstants.MANUFACTURER_ID, mfgPayload)
            .build()

        val newCallback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                super.onStartSuccess(settingsInEffect)
                isAdvertising = true
                Log.d(TAG, "BLE Advertising started successfully")
                onSuccess?.invoke()
            }

            override fun onStartFailure(errorCode: Int) {
                super.onStartFailure(errorCode)
                isAdvertising = false
                Log.e(TAG, "BLE Advertising failed with error code: $errorCode")
                onFailure?.invoke(errorCode)
            }
        }
        callback = newCallback

        advertiser?.startAdvertising(settings, advertiseData, scanResponseData, newCallback)
    }

    /**
     * Refreshes the advertised metadata (e.g. updated member count) when membership changes.
     */
    @SuppressLint("MissingPermission")
    fun updateRoom(room: Room) {
        if (!isAdvertising) return
        val onSuccess = lastOnSuccess
        val onFailure = lastOnFailure
        stopAdvertising()
        startAdvertising(room, onSuccess = onSuccess, onFailure = onFailure)
    }

    @SuppressLint("MissingPermission")
    fun stopAdvertising() {
        val currentAdvertiser = advertiser
        val currentCallback = callback
        if (isAdvertising && currentAdvertiser != null && currentCallback != null) {
            try {
                currentAdvertiser.stopAdvertising(currentCallback)
            } catch (e: Exception) {
                Log.e(TAG, "Error stopping BLE advertising", e)
            }
        }
        isAdvertising = false
        callback = null
    }

    companion object {
        private const val TAG = "RoomAdvertiser"
        const val FORMAT_VERSION = 3
        const val FORMAT_VERSION_V2 = 2
        private const val FLAG_IS_LOCKED = 0x01
        private const val FLAG_HAS_CLASSIC_MAC = 0x02
        private const val FLAG_HAS_L2CAP_PSM = 0x04
        const val MAX_MFG_PAYLOAD_BYTES = 27
        private const val FIXED_HEADER_BYTES = 11
        private const val MAC_BYTES = 6
        private const val PSM_BYTES = 2
        private const val NAME_LEN_BYTES = 1
        private const val PLACEHOLDER_MAC = "02:00:00:00:00:00"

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

        fun isValidClassicMac(address: String?): Boolean {
            if (address.isNullOrBlank()) return false
            if (address.equals(PLACEHOLDER_MAC, ignoreCase = true)) return false
            if (address == "00:00:00:00:00:00") return false
            val parts = address.split(":")
            return parts.size == 6 && parts.all { it.length == 2 && it.toIntOrNull(16) != null }
        }

        fun encodeMacAddress(address: String): ByteArray {
            val parts = address.split(":")
            require(parts.size == 6) { "Invalid MAC address: $address" }
            return ByteArray(6) { idx -> parts[idx].toInt(16).toByte() }
        }

        fun decodeMacAddress(bytes: ByteArray): String {
            require(bytes.size == 6) { "Expected 6 MAC bytes, got ${bytes.size}" }
            return bytes.joinToString(":") { "%02X".format(it.toInt() and 0xFF) }
        }

        fun truncateUtf8Safe(text: String, maxBytes: Int): ByteArray {
            if (maxBytes <= 0) return ByteArray(0)
            val full = text.toByteArray(Charsets.UTF_8)
            if (full.size <= maxBytes) return full
            val sb = StringBuilder()
            var usedBytes = 0
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                val charStr = String(Character.toChars(cp))
                val charBytes = charStr.toByteArray(Charsets.UTF_8).size
                if (usedBytes + charBytes > maxBytes) break
                sb.append(charStr)
                usedBytes += charBytes
                i += Character.charCount(cp)
            }
            return sb.toString().toByteArray(Charsets.UTF_8)
        }

        fun encodeRoomData(room: Room, classicMac: String? = null): ByteArray {
            val baos = ByteArrayOutputStream(MAX_MFG_PAYLOAD_BYTES)
            val dos = DataOutputStream(baos)
            val resolvedMac = ClassicMacResolver.normalize(classicMac)
                ?: ClassicMacResolver.normalize(room.hostBluetoothAddress)
            val includeMac = resolvedMac != null
            val psm = room.l2capPsm.coerceIn(0, 0xFFFF)
            val includePsm = psm > 0
            var flags = 0
            if (room.isLocked) flags = flags or FLAG_IS_LOCKED
            if (includeMac) flags = flags or FLAG_HAS_CLASSIC_MAC
            if (includePsm) flags = flags or FLAG_HAS_L2CAP_PSM
            val versionAndFlags = ((FORMAT_VERSION and 0x0F) shl 4) or (flags and 0x0F)
            val memberCount = room.members.size.coerceIn(0, 255)
            val maxMembers = room.maxMembers.coerceIn(1, 255)

            dos.writeByte(versionAndFlags)
            dos.writeByte(memberCount)
            dos.writeByte(maxMembers)
            dos.writeInt(room.id.hashCode())
            dos.writeInt(room.hostId.hashCode())
            if (includeMac) dos.write(encodeMacAddress(requireNotNull(resolvedMac)))
            if (includePsm) dos.writeShort(psm)

            val overhead = FIXED_HEADER_BYTES +
                (if (includeMac) MAC_BYTES else 0) +
                (if (includePsm) PSM_BYTES else 0) +
                NAME_LEN_BYTES
            val nameBytes = truncateUtf8Safe(room.name, (MAX_MFG_PAYLOAD_BYTES - overhead).coerceAtLeast(0))
            dos.writeByte(nameBytes.size)
            dos.write(nameBytes)
            dos.flush()
            return baos.toByteArray()
        }

        fun decodeRoomData(
            data: ByteArray,
            deviceAddress: String = "",
            rssi: Int = 0
        ): Room? {
            if (data.isEmpty()) return null
            val version = (data[0].toInt() and 0xFF) ushr 4
            return when (version) {
                FORMAT_VERSION -> decodeV3(data)
                FORMAT_VERSION_V2 -> decodeV2(data, fallbackAddress = deviceAddress)
                else -> decodeLegacyV1(data, deviceAddress = deviceAddress)
            }
        }

        private fun decodeV3(data: ByteArray): Room? {
            if (data.size < FIXED_HEADER_BYTES + NAME_LEN_BYTES) return null
            return try {
                val buffer = ByteBuffer.wrap(data)
                val versionAndFlags = buffer.get().toInt() and 0xFF
                val flags = versionAndFlags and 0x0F
                val isLocked = (flags and FLAG_IS_LOCKED) != 0
                val hasClassicMac = (flags and FLAG_HAS_CLASSIC_MAC) != 0
                val hasL2capPsm = (flags and FLAG_HAS_L2CAP_PSM) != 0
                val memberCount = buffer.get().toInt() and 0xFF
                val maxMembers = (buffer.get().toInt() and 0xFF).coerceAtLeast(1)
                val roomIdHash = buffer.int
                val hostIdHash = buffer.int
                val hostAddress = if (hasClassicMac) {
                    if (buffer.remaining() < MAC_BYTES + NAME_LEN_BYTES) return null
                    val macBytes = ByteArray(MAC_BYTES)
                    buffer.get(macBytes)
                    decodeMacAddress(macBytes)
                } else ""
                val l2capPsm = if (hasL2capPsm) {
                    if (buffer.remaining() < PSM_BYTES + NAME_LEN_BYTES) return null
                    buffer.short.toInt() and 0xFFFF
                } else 0
                val nameLen = buffer.get().toInt() and 0xFF
                if (buffer.remaining() < nameLen) return null
                val nameBytes = ByteArray(nameLen)
                buffer.get(nameBytes)
                val roomName = String(nameBytes, Charsets.UTF_8)
                val advertisedMembers = List(memberCount) { idx ->
                    Member(id = "peer_$idx", alias = if (idx == 0) "Host" else "Member", isHost = idx == 0)
                }
                Room(
                    id = "room_$roomIdHash",
                    name = roomName,
                    hostId = "host_$hostIdHash",
                    hostAlias = "Host",
                    hostBluetoothAddress = hostAddress,
                    l2capPsm = l2capPsm,
                    isLocked = isLocked,
                    maxMembers = maxMembers,
                    members = advertisedMembers
                )
            } catch (e: Exception) {
                null
            }
        }

        private fun decodeV2(data: ByteArray, fallbackAddress: String): Room? {
            if (data.size < FIXED_HEADER_BYTES + NAME_LEN_BYTES) return null
            return try {
                val buffer = ByteBuffer.wrap(data)
                val versionAndFlags = buffer.get().toInt() and 0xFF
                val flags = versionAndFlags and 0x0F
                val isLocked = (flags and FLAG_IS_LOCKED) != 0
                val hasClassicMac = (flags and FLAG_HAS_CLASSIC_MAC) != 0
                val memberCount = buffer.get().toInt() and 0xFF
                val maxMembers = (buffer.get().toInt() and 0xFF).coerceAtLeast(1)
                val roomIdHash = buffer.int
                val hostIdHash = buffer.int
                val hostAddress = if (hasClassicMac) {
                    if (buffer.remaining() < MAC_BYTES + NAME_LEN_BYTES) return null
                    val macBytes = ByteArray(MAC_BYTES)
                    buffer.get(macBytes)
                    decodeMacAddress(macBytes)
                } else fallbackAddress
                val nameLen = buffer.get().toInt() and 0xFF
                if (buffer.remaining() < nameLen) return null
                val nameBytes = ByteArray(nameLen)
                buffer.get(nameBytes)
                val roomName = String(nameBytes, Charsets.UTF_8)
                val advertisedMembers = List(memberCount) { idx ->
                    Member(id = "peer_$idx", alias = if (idx == 0) "Host" else "Member", isHost = idx == 0)
                }
                Room(
                    id = "room_$roomIdHash",
                    name = roomName,
                    hostId = "host_$hostIdHash",
                    hostAlias = "Host",
                    hostBluetoothAddress = hostAddress,
                    isLocked = isLocked,
                    maxMembers = maxMembers,
                    members = advertisedMembers
                )
            } catch (e: Exception) {
                null
            }
        }

        private fun decodeLegacyV1(data: ByteArray, deviceAddress: String): Room? {
            if (data.size < 10) return null
            return try {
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
                val advertisedMembers = List(memberCount) { idx ->
                    Member(id = "peer_$idx", alias = if (idx == 0) "Host" else "Member", isHost = idx == 0)
                }
                Room(
                    id = "room_$roomIdHash",
                    name = roomName,
                    hostId = "host_$hostIdHash",
                    hostAlias = "Host",
                    hostBluetoothAddress = deviceAddress,
                    isLocked = isLocked,
                    maxMembers = if (maxMembers == 0) 8 else maxMembers,
                    members = advertisedMembers
                )
            } catch (e: Exception) {
                null
            }
        }
    }
}
