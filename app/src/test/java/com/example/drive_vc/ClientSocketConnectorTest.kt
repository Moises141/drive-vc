package com.example.drive_vc

import com.example.drive_vc.ble.RoomTransport
import com.example.drive_vc.transport.ClientSocketConnector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class ClientSocketConnectorTest {

    @Test
    fun l2capFailureFailsImmediatelyWithoutRfcommAttempt() {
        var l2capAttempts = 0
        var rfcommAttempts = 0
        try {
            ClientSocketConnector.connect(
                preferredTransport = RoomTransport.L2CAP,
                l2capPsm = 141,
                sdkInt = 34,
                connectL2cap = {
                    l2capAttempts++
                    throw IOException("read failed, socket might closed")
                },
                connectRfcomm = {
                    rfcommAttempts++
                    "rfcomm"
                }
            )
            fail("L2CAP failure must not succeed")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("LE L2CAP connection failed on PSM 141"))
            assertTrue(e.message!!.contains("read failed, socket might closed"))
        }
        assertEquals(1, l2capAttempts)
        assertEquals(0, rfcommAttempts)
    }

    @Test
    fun unavailableL2capPlanFailsWithoutRfcommAttempt() {
        var rfcommAttempts = 0
        try {
            ClientSocketConnector.connect(
                preferredTransport = RoomTransport.L2CAP,
                l2capPsm = 0,
                sdkInt = 34,
                connectL2cap = { "l2cap" },
                connectRfcomm = {
                    rfcommAttempts++
                    "rfcomm"
                }
            )
            fail("An L2CAP plan without a PSM must not open RFCOMM")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("LE L2CAP is unavailable"))
        }
        assertEquals(0, rfcommAttempts)
    }

    @Test
    fun classicRfcommPlanStillOpensRfcomm() {
        val opened = ClientSocketConnector.connect(
            preferredTransport = RoomTransport.RFCOMM,
            l2capPsm = 0,
            sdkInt = 28,
            connectL2cap = { "l2cap" },
            connectRfcomm = { "rfcomm" }
        )
        assertEquals("rfcomm", opened)
    }
}
