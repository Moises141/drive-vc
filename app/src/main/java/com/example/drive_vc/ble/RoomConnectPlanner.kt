package com.example.drive_vc.ble

import android.os.Build

enum class RoomTransport {
    L2CAP,
    RFCOMM
}

data class RoomConnectPlan(
    val transport: RoomTransport,
    val deviceAddress: String,
    val l2capPsm: Int = 0
)

/**
 * Chooses how a scanner should open a socket to a discovered host.
 *
 * BLE scan addresses are not Classic RFCOMM identities on modern Android.
 * Prefer LE L2CAP when the host advertised a PSM. Classic RFCOMM is used only
 * when a real Classic MAC was advertised and L2CAP is unavailable. A BLE scan
 * address is never planned as an RFCOMM target.
 */
object RoomConnectPlanner {

    fun plan(
        discoveredRoom: DiscoveredRoom,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): RoomConnectPlan? {
        val bleAddress = discoveredRoom.bleAddress.ifBlank { discoveredRoom.deviceAddress }
        val advertisedClassic = ClassicMacResolver.normalize(discoveredRoom.room.hostBluetoothAddress)
        val listedClassic = ClassicMacResolver.normalize(discoveredRoom.deviceAddress)
            ?.takeIf { classic ->
                bleAddress.isBlank() || !classic.equals(bleAddress, ignoreCase = true)
            }
        val classicMac = advertisedClassic ?: listedClassic
        val psm = sequenceOf(discoveredRoom.l2capPsm, discoveredRoom.room.l2capPsm)
            .firstOrNull { it in 1..0xFFFF }
            ?: 0

        if (psm > 0 && sdkInt >= Build.VERSION_CODES.Q && bleAddress.isNotBlank()) {
            return RoomConnectPlan(
                transport = RoomTransport.L2CAP,
                deviceAddress = bleAddress,
                l2capPsm = psm
            )
        }
        if (classicMac != null) {
            return RoomConnectPlan(
                transport = RoomTransport.RFCOMM,
                deviceAddress = classicMac
            )
        }
        return null
    }
}
