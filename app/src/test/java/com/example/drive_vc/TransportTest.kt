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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.atomic.AtomicBoolean

class TransportTest {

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
    fun unlockedHandshakeExchangesSessionKeyAndAssignsHostChosenId() = runBlocking {
        val pair = TransportPair()
        val server = HostServer(
            room = Room(name = "Convoy", hostId = "host-1", hostAlias = "Lead", maxMembers = 4),
            bluetoothAdapter = null
        )
        val client = ClientConnection.forTesting(
            clientId = "client-controlled-id",
            clientAlias = "Guest",
            transportFactory = { pair.client }
        )
        server.startForTesting()
        try {
            server.acceptTransport(pair.host)
            client.connect()
            withTimeout(5_000) {
                client.connectionState.first { it is ConnectionState.Connected }
                server.members.first { it.size == 2 }
            }
            assertArrayEquals(server.sessionKey, client.sessionKey)
            assertNotNull(client.assignedMemberId)
            assertNotEquals("client-controlled-id", client.assignedMemberId)
        } finally {
            client.disconnect()
            server.stopServer()
            pair.close()
        }
    }

    @Test
    fun lockedHandshakeAuthenticatesPinAndExchangesSessionKey() = runBlocking {
        val pair = TransportPair()
        val server = HostServer(
            room = Room(
                name = "Locked convoy",
                hostId = "host-1",
                hostAlias = "Lead",
                isLocked = true,
                maxMembers = 4
            ),
            roomPin = "4321",
            bluetoothAdapter = null
        )
        val client = ClientConnection.forTesting(
            clientId = "guest",
            clientAlias = "Guest",
            pin = "4321",
            transportFactory = { pair.client }
        )
        server.startForTesting()
        try {
            server.acceptTransport(pair.host)
            client.connect()
            withTimeout(5_000) {
                client.connectionState.first { it is ConnectionState.Connected }
                server.members.first { it.size == 2 }
            }
            assertArrayEquals(server.sessionKey, client.sessionKey)
            assertEquals(2, server.members.value.size)
        } finally {
            client.disconnect()
            server.stopServer()
            pair.close()
        }
    }
}
