package com.example.drive_vc.transport

import com.example.drive_vc.ble.DriveVcConstants
import com.example.drive_vc.ble.RoomTransport
import kotlinx.coroutines.CancellationException
import java.io.IOException

/**
 * Opens the client Bluetooth socket for the planned transport.
 *
 * An L2CAP plan never retries RFCOMM. A BLE scan device is not a Classic
 * RFCOMM identity, so a failed LE connect is reported immediately.
 */
internal object ClientSocketConnector {

    fun <T> connect(
        preferredTransport: RoomTransport,
        l2capPsm: Int,
        sdkInt: Int,
        connectL2cap: () -> T,
        connectRfcomm: () -> T
    ): T {
        if (preferredTransport == RoomTransport.L2CAP) {
            if (l2capPsm !in 1..0xFFFF || sdkInt < DriveVcConstants.L2CAP_MIN_SDK) {
                throw IOException(
                    "LE L2CAP is unavailable for this room (PSM $l2capPsm, API $sdkInt)."
                )
            }
            return try {
                connectL2cap()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val detail = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                throw IOException("LE L2CAP connection failed on PSM $l2capPsm: $detail", e)
            }
        }
        return connectRfcomm()
    }
}
