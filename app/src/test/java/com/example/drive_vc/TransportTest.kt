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

    @Test
    fun hostRejectsMismatchedClientPublicKeyInAuthResponse() = runBlocking {
        val pair = TransportPair()
        val server = HostServer(
            room = Room(
                name = "Locked",
                hostId = "host-1",
                hostAlias = "Lead",
                isLocked = true,
                maxMembers = 4
            ),
            roomPin = "4321",
            bluetoothAdapter = null
        )
        server.startForTesting()
        try {
            server.acceptTransport(pair.host)
            val initialKeyPair = com.example.drive_vc.security.KeyExchange.generateKeyPair()
            val otherKeyPair = com.example.drive_vc.security.KeyExchange.generateKeyPair()
            val joinPayload = com.example.drive_vc.transport.ControlJson.encodeObject(
                linkedMapOf(
                    "clientAlias" to "Guest",
                    "clientPubKeyHex" to HostServer.toHex(
                        com.example.drive_vc.security.KeyExchange.encodePublicKey(initialKeyPair.public)
                    )
                )
            ).toByteArray(Charsets.UTF_8)
            com.example.drive_vc.model.Packet(
                com.example.drive_vc.model.PacketType.JOIN_REQUEST,
                "guest",
                payload = joinPayload
            ).writeToStream(pair.client.outputStream)

            val challenge = com.example.drive_vc.model.Packet.readFromStream(pair.client.inputStream)
            assertEquals(com.example.drive_vc.model.PacketType.AUTH_CHALLENGE, challenge.type)

            val authPayload = com.example.drive_vc.transport.ControlJson.encodeObject(
                linkedMapOf(
                    "clientPubKeyHex" to HostServer.toHex(
                        com.example.drive_vc.security.KeyExchange.encodePublicKey(otherKeyPair.public)
                    ),
                    "encAuthPayloadHex" to "00"
                )
            ).toByteArray(Charsets.UTF_8)
            com.example.drive_vc.model.Packet(
                com.example.drive_vc.model.PacketType.AUTH_RESPONSE,
                "guest",
                payload = authPayload
            ).writeToStream(pair.client.outputStream)

            val reject = withTimeout(5_000) {
                com.example.drive_vc.model.Packet.readFromStream(pair.client.inputStream)
            }
            assertEquals(com.example.drive_vc.model.PacketType.JOIN_REJECT, reject.type)
            val reason = com.example.drive_vc.transport.ControlJson.parseObject(
                String(reject.payload, Charsets.UTF_8)
            )["reason"]
            assertEquals("Client public key mismatch", reason)
        } finally {
            server.stopServer()
            pair.close()
        }
    }

    @Test
    fun clientRejectsMismatchedHostPublicKeyInJoinAccept() = runBlocking {
        val pair = TransportPair()
        val client = ClientConnection.forTesting(
            clientId = "guest",
            clientAlias = "Guest",
            pin = "4321",
            transportFactory = { pair.client }
        )
        try {
            client.connect()
            val joinReq = withTimeout(5_000) {
                com.example.drive_vc.model.Packet.readFromStream(pair.host.inputStream)
            }
            assertEquals(com.example.drive_vc.model.PacketType.JOIN_REQUEST, joinReq.type)

            val hostKey1 = com.example.drive_vc.security.KeyExchange.generateKeyPair()
            val hostKey2 = com.example.drive_vc.security.KeyExchange.generateKeyPair()
            val challengePayload = com.example.drive_vc.transport.ControlJson.encodeObject(
                linkedMapOf(
                    "hostPubKeyHex" to HostServer.toHex(
                        com.example.drive_vc.security.KeyExchange.encodePublicKey(hostKey1.public)
                    ),
                    "salt" to HostServer.toHex(PinAuth.generateSalt()),
                    "challenge" to HostServer.toHex(PinAuth.generateChallenge())
                )
            ).toByteArray(Charsets.UTF_8)
            com.example.drive_vc.model.Packet(
                com.example.drive_vc.model.PacketType.AUTH_CHALLENGE,
                "host",
                payload = challengePayload
            ).writeToStream(pair.host.outputStream)

            val authResp = withTimeout(5_000) {
                com.example.drive_vc.model.Packet.readFromStream(pair.host.inputStream)
            }
            assertEquals(com.example.drive_vc.model.PacketType.AUTH_RESPONSE, authResp.type)

            val acceptPayload = com.example.drive_vc.transport.ControlJson.encodeObject(
                linkedMapOf(
                    "hostPubKeyHex" to HostServer.toHex(
                        com.example.drive_vc.security.KeyExchange.encodePublicKey(hostKey2.public)
                    ),
                    "encAcceptHex" to "00"
                )
            ).toByteArray(Charsets.UTF_8)
            com.example.drive_vc.model.Packet(
                com.example.drive_vc.model.PacketType.JOIN_ACCEPT,
                "host",
                payload = acceptPayload
            ).writeToStream(pair.host.outputStream)

            val state = withTimeout(5_000) {
                client.connectionState.first { it is ConnectionState.Rejected }
            } as ConnectionState.Rejected
            assertEquals("Host public key mismatch", state.reason)
        } finally {
            client.disconnect()
            pair.close()
        }
    }

    @Test
    fun leaveFlushesLeavePacketBeforeClosing() = runBlocking {
        val pair = TransportPair()
        val server = HostServer(
            room = Room(name = "Convoy", hostId = "host-1", hostAlias = "Lead", maxMembers = 4),
            bluetoothAdapter = null
        )
        val client = ClientConnection.forTesting(
            clientId = "guest",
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

            client.leave()
            withTimeout(5_000) {
                server.members.first { it.size == 1 }
                client.connectionState.first { it is ConnectionState.Disconnected }
            }
            Unit
        } finally {
            client.disconnect()
            server.stopServer()
            pair.close()
        }
    }
}
