package com.example.drive_vc.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.os.Build
import android.util.Log
import com.example.drive_vc.ble.DriveVcConstants
import com.example.drive_vc.model.Member
import com.example.drive_vc.model.Packet
import com.example.drive_vc.model.PacketType
import com.example.drive_vc.model.Room
import com.example.drive_vc.security.KeyExchange
import com.example.drive_vc.security.PinAuth
import com.example.drive_vc.security.ReplayWindow
import com.example.drive_vc.security.SessionCrypto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.security.KeyPair
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class HostServer(
    val room: Room,
    private val roomPin: String = "",
    private val bluetoothAdapter: BluetoothAdapter? = try { BluetoothAdapter.getDefaultAdapter() } catch (e: Throwable) { null },
    private val handshakeTimeoutMs: Long = DEFAULT_HANDSHAKE_TIMEOUT_MS
) {
    private var serverSocket: BluetoothServerSocket? = null
    private var l2capServerSocket: BluetoothServerSocket? = null
    @Volatile var l2capPsm: Int = 0
        private set
    @Volatile private var isRunning = false
    private val serverJob = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.IO + serverJob)
    val sessionKey: ByteArray = SessionCrypto.generateSessionKey()
    private val connectedClients = ConcurrentHashMap<String, ClientHandler>()
    private val replayWindow = ReplayWindow()
    private val membershipLock = Any()

    private val _members = MutableStateFlow(
        listOf(Member(id = room.hostId, alias = room.hostAlias, bluetoothAddress = "", isHost = true))
    )
    val members: StateFlow<List<Member>> = _members.asStateFlow()
    private val _incomingAudioPackets = MutableSharedFlow<Packet>(extraBufferCapacity = 64)
    val incomingAudioPackets: SharedFlow<Packet> = _incomingAudioPackets.asSharedFlow()

    internal fun startForTesting() {
        isRunning = true
    }

    @SuppressLint("MissingPermission")
    fun startServer(): Boolean {
        if (isRunning) return true
        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled) {
            Log.e(TAG, "Bluetooth adapter not available or disabled")
            return false
        }
        var bound = false
        if (Build.VERSION.SDK_INT >= DriveVcConstants.L2CAP_MIN_SDK) {
            try {
                val l2capSocket = bluetoothAdapter.listenUsingInsecureL2capChannel()
                l2capServerSocket = l2capSocket
                l2capPsm = l2capSocket.psm
                bound = true
                Log.d(TAG, "HostServer listening on LE L2CAP PSM $l2capPsm")
            } catch (e: Exception) {
                l2capServerSocket = null
                l2capPsm = 0
                Log.e(TAG, "Unable to open LE L2CAP server socket", e)
            }
        }
        try {
            serverSocket = bluetoothAdapter.listenUsingInsecureRfcommWithServiceRecord(
                "Drive_VC_Audio", DriveVcConstants.RFCOMM_UUID
            )
            bound = true
            Log.d(TAG, "HostServer listening on RFCOMM...")
        } catch (e: Exception) {
            serverSocket = null
            Log.e(TAG, "Unable to open RFCOMM server socket", e)
        }
        if (!bound) {
            stopServer()
            return false
        }

        isRunning = true
        l2capServerSocket?.let { listeningSocket ->
            scope.launch { acceptLoop(listeningSocket, "L2CAP") }
        }
        serverSocket?.let { listeningSocket ->
            scope.launch { acceptLoop(listeningSocket, "RFCOMM") }
        }
        return true
    }

    private fun acceptLoop(listeningSocket: BluetoothServerSocket, label: String) {
        try {
            while (isRunning) {
                val socket = try {
                    listeningSocket.accept()
                } catch (e: IOException) {
                    if (!isRunning) break
                    Log.e(TAG, "$label server socket accept failed", e)
                    null
                }
                if (socket != null) handleNewSocket(socket)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in HostServer $label listen loop", e)
        }
    }

    private fun handleNewSocket(socket: BluetoothSocket) {
        acceptTransport(BluetoothTransportSocket(socket))
    }

    internal fun acceptTransport(transport: TransportSocket) {
        val handler = ClientHandler(transport)
        scope.launch { handler.runHandler() }
    }

    fun stopServer() {
        isRunning = false
        try {
            serverSocket?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Error closing RFCOMM server socket", e)
        }
        try {
            l2capServerSocket?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Error closing L2CAP server socket", e)
        }
        serverSocket = null
        l2capServerSocket = null
        l2capPsm = 0
        connectedClients.values.forEach { it.close() }
        connectedClients.clear()
        replayWindow.clear()
        serverJob.cancel()
        // Zero sessionKey only after all HostServer coroutines finish so in-flight frames
        // do not encrypt/decrypt with a wiped key.
        serverJob.invokeOnCompletion { sessionKey.fill(0) }
    }

    fun broadcastPacket(packet: Packet, excludeClientId: String? = null) {
        val frame = packet.toByteArray()
        connectedClients.forEach { (memberId, handler) ->
            if (memberId != excludeClientId) handler.enqueueFrame(packet.type, frame)
        }
    }

    private fun updateAndBroadcastMemberList() {
        val sanitized = _members.value.map { it.copy(bluetoothAddress = "") }
        val packet = Packet(
            type = PacketType.MEMBER_LIST,
            senderId = room.hostId,
            payload = ControlJson.encodeMemberList(sanitized).toByteArray(Charsets.UTF_8)
        )
        broadcastPacket(packet)
    }

    private inner class ClientHandler(private val transport: TransportSocket) {
        private var assignedMemberId = ""
        private var clientAlias = ""
        @Volatile private var isHandshakeDone = false
        private var pendingAuth: PendingAuth? = null
        private val closed = AtomicBoolean(false)
        private val rateLimitKey = transport.remoteAddress.takeIf { it.isNotBlank() } ?: "peer_unknown"
        private val outboundQueue = OutboundQueue(TAG)
        private val writerJob: Job = scope.launch {
            try {
                outboundQueue.drainTo(transport.outputStream)
            } catch (e: Exception) {
                Log.e(TAG, "Error writing packet to member $assignedMemberId", e)
                close()
            }
        }

        fun enqueueFrame(type: PacketType, frame: ByteArray): Boolean =
            !closed.get() && outboundQueue.enqueue(type, frame)

        fun sendPacket(packet: Packet) {
            enqueueFrame(packet.type, packet.toByteArray())
        }

        suspend fun runHandler() {
            val watchdog = scope.launch {
                delay(handshakeTimeoutMs)
                if (!isHandshakeDone && !closed.get()) {
                    Log.w(TAG, "Handshake timed out; closing client socket")
                    close()
                }
            }
            try {
                val input = transport.inputStream
                while (isRunning && !closed.get()) {
                    val packet = Packet.readFromStream(
                        input,
                        if (isHandshakeDone) Packet.MAX_PAYLOAD_BYTES else Packet.MAX_HANDSHAKE_PAYLOAD_BYTES
                    )
                    if (isHandshakeDone) {
                        handlePacket(packet)
                    } else {
                        handleHandshake(packet)
                        if (isHandshakeDone) watchdog.cancel()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.d(TAG, "Client $assignedMemberId disconnected: ${e.message}")
            } finally {
                watchdog.cancel()
                onClientDisconnected()
            }
        }

        private suspend fun handleHandshake(packet: Packet) {
            if (packet.type != PacketType.JOIN_REQUEST && packet.type != PacketType.AUTH_RESPONSE) {
                sendReject("Invalid handshake sequence")
                return
            }
            if (packet.type == PacketType.JOIN_REQUEST) {
                val json = ControlJson.parseObject(String(packet.payload, Charsets.UTF_8))
                clientAlias = json["clientAlias"].takeUnless { it.isNullOrEmpty() } ?: "Unknown"
                val clientPubKeyBytes = try {
                    fromHex(json["clientPubKeyHex"] ?: "")
                } catch (e: Exception) {
                    sendReject("Invalid ECDH public key")
                    return
                }
                if (clientPubKeyBytes.isEmpty()) {
                    sendReject("Missing ECDH public key")
                    return
                }
                if (_members.value.size >= room.maxMembers) {
                    sendReject("Room is full")
                    return
                }
                val clientPublicKey = try {
                    KeyExchange.decodePublicKey(clientPubKeyBytes)
                } catch (e: Exception) {
                    sendReject("Invalid ECDH public key")
                    return
                }

                if (room.isLocked) {
                    if (PinAuth.isBlocked(rateLimitKey)) {
                        val mins = (PinAuth.getRemainingBlockTimeMs(rateLimitKey) / 1000) / 60
                        sendReject("Too many failed attempts. Blocked for $mins minute(s).")
                        return
                    }
                    val hostKeyPair = KeyExchange.generateKeyPair()
                    val hostPublicBytes = KeyExchange.encodePublicKey(hostKeyPair.public)
                    val salt = PinAuth.generateSalt()
                    val challenge = PinAuth.generateChallenge()
                    pendingAuth = PendingAuth(hostKeyPair, hostPublicBytes, clientPubKeyBytes, salt, challenge)
                    val payload = ControlJson.encodeObject(
                        linkedMapOf(
                            "hostPubKeyHex" to toHex(hostPublicBytes),
                            "salt" to toHex(salt),
                            "challenge" to toHex(challenge)
                        )
                    ).toByteArray(Charsets.UTF_8)
                    sendPacket(Packet(PacketType.AUTH_CHALLENGE, room.hostId, payload = payload))
                } else {
                    val hostKeyPair = KeyExchange.generateKeyPair()
                    val hostPublicBytes = KeyExchange.encodePublicKey(hostKeyPair.public)
                    val shared = KeyExchange.computeSharedSecret(hostKeyPair, clientPublicKey)
                    val transcript = KeyExchange.buildTranscript(hostPublicBytes, clientPubKeyBytes)
                    val keys = KeyExchange.deriveHandshakeKeys(shared, transcript)
                    try {
                        acceptClient(hostPublicBytes, keys.wrapKey, transcript, null)
                    } finally {
                        shared.fill(0)
                        keys.wrapKey.fill(0)
                        keys.authMacKey.fill(0)
                    }
                }
                return
            }

            val pending = pendingAuth
            pendingAuth = null
            if (pending == null) {
                sendReject("No pending challenge found")
                return
            }
            if (PinAuth.isBlocked(rateLimitKey)) {
                val mins = (PinAuth.getRemainingBlockTimeMs(rateLimitKey) / 1000) / 60
                sendReject("Too many failed attempts. Blocked for $mins minute(s).")
                return
            }
            val json = ControlJson.parseObject(String(packet.payload, Charsets.UTF_8))
            val clientPubBytes = try {
                fromHex(json["clientPubKeyHex"] ?: "")
            } catch (e: Exception) {
                sendReject("Invalid ECDH public key")
                return
            }
            if (!KeyExchange.constantTimeEquals(pending.clientPubKeyBytes, clientPubBytes)) {
                sendReject("Client public key mismatch")
                return
            }
            val encryptedAuth = try {
                fromHex(json["encAuthPayloadHex"] ?: "")
            } catch (e: Exception) {
                sendReject("Malformed auth response")
                return
            }
            val clientPublicKey = try {
                KeyExchange.decodePublicKey(clientPubBytes)
            } catch (e: Exception) {
                sendReject("Invalid ECDH public key")
                return
            }
            var shared: ByteArray? = null
            var keys: KeyExchange.DerivedHandshakeKeys? = null
            var pinKey: ByteArray? = null
            try {
                val computedShared = KeyExchange.computeSharedSecret(pending.hostKeyPair, clientPublicKey)
                shared = computedShared
                val transcript = KeyExchange.buildTranscript(
                    pending.hostPubKeyBytes, clientPubBytes, pending.salt, pending.challenge
                )
                val derivedKeys = KeyExchange.deriveHandshakeKeys(computedShared, transcript)
                keys = derivedKeys
                val auth = try {
                    val plain = SessionCrypto.decrypt(encryptedAuth, derivedKeys.wrapKey, transcript)
                    ControlJson.parseObject(String(plain, Charsets.UTF_8))
                } catch (e: Exception) {
                    sendReject("Failed to decrypt auth response")
                    return
                }
                val clientProof = try {
                    fromHex(auth["clientProofHex"] ?: "")
                } catch (e: Exception) {
                    ByteArray(0)
                }
                val derivedPinKey = PinAuth.deriveKey(roomPin, pending.salt)
                pinKey = derivedPinKey
                val expectedProof = KeyExchange.computeClientProof(derivedKeys.authMacKey, derivedPinKey, pending.challenge)
                if (!KeyExchange.constantTimeEquals(expectedProof, clientProof)) {
                    val blocked = PinAuth.recordFailure(rateLimitKey)
                    if (blocked) {
                        val mins = (PinAuth.getRemainingBlockTimeMs(rateLimitKey) / 1000) / 60
                        sendReject("Too many failed attempts. Blocked for $mins minute(s).")
                    } else {
                        sendReject("Invalid PIN. Please try again.")
                    }
                    return
                }
                PinAuth.recordSuccess(rateLimitKey)
                val hostProof = KeyExchange.computeHostProof(derivedKeys.authMacKey, derivedPinKey, pending.challenge)
                acceptClient(pending.hostPubKeyBytes, derivedKeys.wrapKey, transcript, toHex(hostProof))
            } finally {
                shared?.fill(0)
                pinKey?.fill(0)
                keys?.wrapKey?.fill(0)
                keys?.authMacKey?.fill(0)
            }
        }

        private suspend fun acceptClient(
            hostPubKeyBytes: ByteArray,
            wrapKey: ByteArray,
            transcript: ByteArray,
            hostProofHex: String?
        ) {
            val newId = UUID.randomUUID().toString()
            val added = synchronized(membershipLock) {
                if (_members.value.size >= room.maxMembers) {
                    false
                } else {
                    assignedMemberId = newId
                    _members.update { it + Member(id = newId, alias = clientAlias, bluetoothAddress = "", isHost = false) }
                    isHandshakeDone = true
                    true
                }
            }
            if (!added) {
                sendReject("Room is full")
                return
            }

            val secretFields = linkedMapOf<String, Any?>(
                "assignedMemberId" to newId,
                "sessionKeyHex" to toHex(sessionKey)
            )
            if (hostProofHex != null) secretFields["hostProofHex"] = hostProofHex
            val encryptedAccept = SessionCrypto.encrypt(
                ControlJson.encodeObject(secretFields).toByteArray(Charsets.UTF_8),
                wrapKey,
                transcript
            )
            val payload = ControlJson.encodeObject(
                linkedMapOf(
                    "hostPubKeyHex" to toHex(hostPubKeyBytes),
                    "encAcceptHex" to toHex(encryptedAccept)
                )
            ).toByteArray(Charsets.UTF_8)
            // Enqueue JOIN_ACCEPT before registering in connectedClients so concurrent
            // MEMBER_LIST/AUDIO broadcasts can never race ahead of JOIN_ACCEPT.
            sendPacket(Packet(PacketType.JOIN_ACCEPT, room.hostId, payload = payload))

            val registered = synchronized(membershipLock) {
                if (!closed.get() && isRunning) {
                    connectedClients[newId] = this
                    true
                } else {
                    _members.update { it.filterNot { member -> member.id == newId } }
                    false
                }
            }
            if (registered) {
                updateAndBroadcastMemberList()
            }
        }

        private suspend fun sendReject(reason: String) {
            val payload = ControlJson.encodeObject(linkedMapOf("reason" to reason)).toByteArray(Charsets.UTF_8)
            enqueueFrame(PacketType.JOIN_REJECT, Packet(PacketType.JOIN_REJECT, room.hostId, payload = payload).toByteArray())
            outboundQueue.closeForFlush()
            withTimeoutOrNull(1_000L) { writerJob.join() }
            close()
        }

        private fun handlePacket(packet: Packet) {
            if (packet.senderId != assignedMemberId) {
                Log.w(TAG, "Dropping packet with spoofed senderId=${packet.senderId} from $assignedMemberId")
                return
            }
            when (packet.type) {
                PacketType.AUDIO -> {
                    if (!replayWindow.checkAndMark(assignedMemberId, packet.sequenceNumber)) {
                        Log.w(TAG, "Dropping replayed audio packet seq=${packet.sequenceNumber} from $assignedMemberId")
                        return
                    }
                    broadcastPacket(packet, excludeClientId = assignedMemberId)
                    _incomingAudioPackets.tryEmit(packet)
                }
                PacketType.LEAVE -> close()
                PacketType.JOIN_REQUEST, PacketType.AUTH_RESPONSE ->
                    Log.w(TAG, "Ignoring unexpected ${packet.type} from authenticated member $assignedMemberId")
                else -> Log.w(TAG, "Dropping unexpected ${packet.type} packet from member $assignedMemberId")
            }
        }

        private fun onClientDisconnected() {
            pendingAuth = null
            if (isHandshakeDone && assignedMemberId.isNotEmpty()) {
                val removed = synchronized(membershipLock) {
                    val removedClient = connectedClients.remove(assignedMemberId, this)
                    val hadMember = _members.value.any { it.id == assignedMemberId }
                    if (removedClient || hadMember) {
                        replayWindow.removeSender(assignedMemberId)
                        _members.update { it.filterNot { member -> member.id == assignedMemberId } }
                        removedClient
                    } else {
                        false
                    }
                }
                if (removed) updateAndBroadcastMemberList()
            }
            close()
        }

        fun close() {
            if (closed.compareAndSet(false, true)) {
                outboundQueue.closeImmediately()
                writerJob.cancel()
                try {
                    transport.close()
                } catch (e: Exception) {
                    Log.e(TAG, "Error closing client socket", e)
                }
            }
        }
    }

    private data class PendingAuth(
        val hostKeyPair: KeyPair,
        val hostPubKeyBytes: ByteArray,
        val clientPubKeyBytes: ByteArray,
        val salt: ByteArray,
        val challenge: ByteArray
    )

    companion object {
        private const val TAG = "HostServer"
        const val DEFAULT_HANDSHAKE_TIMEOUT_MS: Long = 10_000L

        fun toHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

        fun fromHex(hex: String): ByteArray {
            require(hex.length % 2 == 0) { "Invalid hex string length" }
            val data = ByteArray(hex.length / 2)
            var i = 0
            while (i < hex.length) {
                val high = Character.digit(hex[i], 16)
                val low = Character.digit(hex[i + 1], 16)
                require(high >= 0 && low >= 0) { "Invalid hex character" }
                data[i / 2] = ((high shl 4) + low).toByte()
                i += 2
            }
            return data
        }
    }
}
