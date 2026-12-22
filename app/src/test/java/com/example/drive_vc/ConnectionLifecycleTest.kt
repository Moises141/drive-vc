package com.example.drive_vc

import com.example.drive_vc.model.Room
import com.example.drive_vc.security.PinAuth
import com.example.drive_vc.transport.ClientConnection
import com.example.drive_vc.transport.ConnectionState
import com.example.drive_vc.transport.HostServer
import com.example.drive_vc.transport.TransportSocket
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.atomic.AtomicBoolean

class ConnectionLifecycleTest {

    private class TransportPair {
        private val hostInput = PipedInputStream(64 * 1024)
        private val clientOutput = PipedOutputStream(hostInput)
        private val clientInput = PipedInputStream(64 * 1024)
        private val hostOutput = PipedOutputStream(clientInput)

        val host: TransportSocket = StreamTransport(hostInput, hostOutput)
        val client: TransportSocket = StreamTransport(clientInput, clientOutput)

        fun close() {
            runCatching { host.close() }
            runCatching { client.close() }
        }
    }

    private class StreamTransport(
        override val inputStream: PipedInputStream,
        override val outputStream: PipedOutputStream
    ) : TransportSocket {
        override val remoteAddress: String = "AA:BB:CC:DD:EE:FF"
        private val closed = AtomicBoolean(false)
        override fun close() {
            if (closed.compareAndSet(false, true)) {
                runCatching { inputStream.close() }
                runCatching { outputStream.close() }
            }
        }
    }

    @Before
    fun resetRateLimiter() {
        PinAuth.resetRateLimiter()
    }

    @Test
    fun clientJoinLeaveAndMidSessionDropCleanUpSessionState() = runBlocking {
        val server = HostServer(
            room = Room(name = "Lifecycle Convoy", hostId = "host-1", hostAlias = "Lead", maxMembers = 4),
            bluetoothAdapter = null
        )
        server.startForTesting()

        val joinPair = TransportPair()
        val joiningClient = ClientConnection.forTesting(
            clientId = "guest-join",
            clientAlias = "Guest Join",
            transportFactory = { joinPair.client }
        )
        try {
            assertEquals(ConnectionState.Disconnected, joiningClient.connectionState.value)
            assertEquals(1, server.members.value.size)

            server.acceptTransport(joinPair.host)
            joiningClient.connect()
            withTimeout(5_000) {
                joiningClient.connectionState.first { it is ConnectionState.Connected }
                server.members.first { it.size == 2 }
                joiningClient.members.first { it.size == 2 }
            }

            assertEquals(ConnectionState.Connected, joiningClient.connectionState.value)
            assertNotNull(joiningClient.sessionKey)
            assertNotNull(joiningClient.assignedMemberId)
            assertEquals("Lead", server.members.value.first().alias)
            assertTrue(server.members.value.any { it.alias == "Guest Join" })
            assertTrue(joiningClient.members.value.any { it.isHost })

            joiningClient.leave()
            withTimeout(5_000) {
                joiningClient.connectionState.first { it is ConnectionState.Disconnected }
                server.members.first { it.size == 1 }
            }
            assertEquals(ConnectionState.Disconnected, joiningClient.connectionState.value)
            assertNull(joiningClient.sessionKey)
            assertEquals(1, server.members.value.size)
            assertEquals("host-1", server.members.value.single().id)
        } finally {
            joiningClient.disconnect()
            joinPair.close()
        }

        val dropPair = TransportPair()
        val droppingClient = ClientConnection.forTesting(
            clientId = "guest-drop",
            clientAlias = "Guest Drop",
            transportFactory = { dropPair.client }
        )
        try {
            server.acceptTransport(dropPair.host)
            droppingClient.connect()
            withTimeout(5_000) {
                droppingClient.connectionState.first { it is ConnectionState.Connected }
                server.members.first { it.size == 2 }
            }
            assertEquals(ConnectionState.Connected, droppingClient.connectionState.value)
            assertNotNull(droppingClient.sessionKey)

            dropPair.close()
            withTimeout(5_000) {
                droppingClient.connectionState.first {
                    it is ConnectionState.Disconnected || it is ConnectionState.Error
                }
                server.members.first { it.size == 1 }
            }
            assertTrue(
                droppingClient.connectionState.value is ConnectionState.Disconnected ||
                    droppingClient.connectionState.value is ConnectionState.Error
            )
            assertNull(droppingClient.sessionKey)
            assertEquals(1, server.members.value.size)
            assertEquals("host-1", server.members.value.single().id)
        } finally {
            droppingClient.disconnect()
            dropPair.close()
            server.stopServer()
        }
    }
}
