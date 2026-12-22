package com.example.drive_vc.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.Build
import android.util.Log
import com.example.drive_vc.ble.DriveVcConstants
import com.example.drive_vc.ble.RoomTransport
import com.example.drive_vc.model.Member
import com.example.drive_vc.model.Packet
import com.example.drive_vc.model.PacketType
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

sealed class ConnectionState {
    object Disconnected : ConnectionState()
    object Connecting : ConnectionState()
    object Authenticating : ConnectionState()
    object Connected : ConnectionState()
    data class Rejected(val reason: String) : ConnectionState()
    data class Error(val message: String) : ConnectionState()
}

class ClientConnection private constructor(
    private val device: BluetoothDevice?,
    private val clientId: String,
    private val clientAlias: String,
    private val pin: String,
    private val transportFactory: (suspend () -> TransportSocket)?,
    private val handshakeTimeoutMs: Long,
    private val l2capPsm: Int = 0,
    private val preferredTransport: RoomTransport = RoomTransport.RFCOMM
) {

    constructor(
        device: BluetoothDevice,
        clientId: String,
        clientAlias: String,
        pin: String = "",
        l2capPsm: Int = 0,
        preferredTransport: RoomTransport = RoomTransport.RFCOMM
    ) : this(
        device,
        clientId,
        clientAlias,
        pin,
        null,
        DEFAULT_HANDSHAKE_TIMEOUT_MS,
        l2capPsm,
        preferredTransport
    )

    @Volatile
    private var transport: TransportSocket? = null
    private val clientJob = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.IO + clientJob)
    private val closed = AtomicBoolean(false)
    private val replayWindow = ReplayWindow()
    private val outboundQueue = OutboundQueue(TAG)
    private var writerJob: Job? = null

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _members = MutableStateFlow<List<Member>>(emptyList())
    val members: StateFlow<List<Member>> = _members.asStateFlow()

    private val _incomingAudioPackets = MutableSharedFlow<Packet>(extraBufferCapacity = 64)
    val incomingAudioPackets: SharedFlow<Packet> = _incomingAudioPackets.asSharedFlow()

    @Volatile
    var sessionKey: ByteArray? = null
        private set

    @Volatile
    var assignedMemberId: String? = null
        private set

    private val sequenceNumber = AtomicLong(0L)

    @SuppressLint("MissingPermission")
    fun connect() {
        if (_connectionState.value == ConnectionState.Connecting ||
            _connectionState.value == ConnectionState.Connected
        ) return

        _connectionState.value = ConnectionState.Connecting
        scope.launch {
            try {
                val createdTransport = if (transportFactory != null) {
                    transportFactory.invoke()
                } else {
                    val btDevice = requireNotNull(device) { "BluetoothDevice is required" }
                    BluetoothTransportSocket(connectPreferredSocket(btDevice))
                }
                transport = createdTransport
                startWriter(createdTransport)
                executeHandshake(createdTransport)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Error connecting to device", e)
                closeSession(ConnectionState.Error(e.message ?: "Connection failed"))
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectPreferredSocket(device: BluetoothDevice): BluetoothSocket {
        return ClientSocketConnector.connect(
            preferredTransport = preferredTransport,
            l2capPsm = l2capPsm,
            sdkInt = Build.VERSION.SDK_INT,
            connectL2cap = {
                val l2capSocket = device.createInsecureL2capChannel(l2capPsm)
                try {
                    l2capSocket.connect()
                    Log.d(TAG, "Connected LE L2CAP socket on PSM $l2capPsm")
                    l2capSocket
                } catch (e: Exception) {
                    runCatching { l2capSocket.close() }
                    throw e
                }
            },
            connectRfcomm = {
                val rfcommSocket = device.createInsecureRfcommSocketToServiceRecord(
                    DriveVcConstants.RFCOMM_UUID
                )
                try {
                    rfcommSocket.connect()
                    Log.d(TAG, "Connected RFCOMM socket")
                    rfcommSocket
                } catch (e: Exception) {
                    runCatching { rfcommSocket.close() }
                    throw e
                }
            }
        )
    }

    private fun startWriter(currentTransport: TransportSocket) {
        writerJob = scope.launch {
            try {
                outboundQueue.drainTo(currentTransport.outputStream)
            } catch (e: Exception) {
                Log.e(TAG, "Error writing packet on client connection", e)
                if (!closed.get()) closeSession(ConnectionState.Disconnected)
            }
        }
    }

    private suspend fun executeHandshake(currentTransport: TransportSocket) {
        val inputStream = currentTransport.inputStream
        val clientKeyPair = KeyExchange.generateKeyPair()
        val clientPubKeyBytes = KeyExchange.encodePublicKey(clientKeyPair.public)
        val clientPubKeyHex = HostServer.toHex(clientPubKeyBytes)
        var derivedKeys: KeyExchange.DerivedHandshakeKeys? = null
        var handshakeTranscript: ByteArray? = null
        var expectedHostPubKeyBytes: ByteArray? = null
        var expectedHostProof: ByteArray? = null

        val joinPayload = ControlJson.encodeObject(
            linkedMapOf(
                "clientAlias" to clientAlias,
                "clientPubKeyHex" to clientPubKeyHex
            )
        ).toByteArray(Charsets.UTF_8)
        enqueueFrame(
            PacketType.JOIN_REQUEST,
            Packet(PacketType.JOIN_REQUEST, clientId, payload = joinPayload).toByteArray()
        )

        val handshakeDone = AtomicBoolean(false)
        val handshakeWatchdog = scope.launch {
            delay(handshakeTimeoutMs)
            if (!handshakeDone.get() && !closed.get()) {
                closeSession(ConnectionState.Error("Handshake timed out"))
            }
        }
        try {
            while (!handshakeDone.get() && !closed.get()) {
                val packet = Packet.readFromStream(inputStream, Packet.MAX_HANDSHAKE_PAYLOAD_BYTES)
                when (packet.type) {
                    PacketType.AUTH_CHALLENGE -> {
                        _connectionState.value = ConnectionState.Authenticating
                        val json = ControlJson.parseObject(String(packet.payload, Charsets.UTF_8))
                        val hostPubKeyBytes = HostServer.fromHex(json["hostPubKeyHex"] ?: "")
                        val salt = HostServer.fromHex(json["salt"] ?: "")
                        val challenge = HostServer.fromHex(json["challenge"] ?: "")
                        val hostPubKey = KeyExchange.decodePublicKey(hostPubKeyBytes)
                        val sharedSecret = KeyExchange.computeSharedSecret(clientKeyPair, hostPubKey)
                        var pinKey: ByteArray? = null
                        try {
                            val transcript = KeyExchange.buildTranscript(
                                hostPubKeyBytes, clientPubKeyBytes, salt, challenge
                            )
                            derivedKeys?.let { old ->
                                old.wrapKey.fill(0)
                                old.authMacKey.fill(0)
                            }
                            expectedHostProof?.fill(0)
                            val keys = KeyExchange.deriveHandshakeKeys(sharedSecret, transcript)
                            derivedKeys = keys
                            handshakeTranscript = transcript
                            expectedHostPubKeyBytes = hostPubKeyBytes
                            val derivedPinKey = PinAuth.deriveKey(pin, salt)
                            pinKey = derivedPinKey
                            val clientProof = KeyExchange.computeClientProof(
                                keys.authMacKey, derivedPinKey, challenge
                            )
                            expectedHostProof = KeyExchange.computeHostProof(
                                keys.authMacKey, derivedPinKey, challenge
                            )
                            val authPlain = ControlJson.encodeObject(
                                linkedMapOf("clientProofHex" to HostServer.toHex(clientProof))
                            ).toByteArray(Charsets.UTF_8)
                            val encryptedAuth = SessionCrypto.encrypt(authPlain, keys.wrapKey, transcript)
                            val authPayload = ControlJson.encodeObject(
                                linkedMapOf(
                                    "clientPubKeyHex" to clientPubKeyHex,
                                    "encAuthPayloadHex" to HostServer.toHex(encryptedAuth)
                                )
                            ).toByteArray(Charsets.UTF_8)
                            enqueueFrame(
                                PacketType.AUTH_RESPONSE,
                                Packet(PacketType.AUTH_RESPONSE, clientId, payload = authPayload).toByteArray()
                            )
                        } finally {
                            sharedSecret.fill(0)
                            pinKey?.fill(0)
                        }
                    }
                    PacketType.JOIN_ACCEPT -> {
                        if (pin.isNotEmpty() && expectedHostProof == null) {
                            handshakeDone.set(true)
                            closeSession(ConnectionState.Rejected("Host skipped required PIN authentication"))
                            return
                        }
                        val json = ControlJson.parseObject(String(packet.payload, Charsets.UTF_8))
                        val hostPubKeyHex = json["hostPubKeyHex"] ?: ""
                        val encAcceptHex = json["encAcceptHex"] ?: ""
                        if (hostPubKeyHex.isEmpty() || encAcceptHex.isEmpty()) {
                            handshakeDone.set(true)
                            closeSession(ConnectionState.Error("Malformed JOIN_ACCEPT from host"))
                            return
                        }
                        val hostPubKeyBytes = HostServer.fromHex(hostPubKeyHex)
                        val challengeHostPubKey = expectedHostPubKeyBytes
                        if (challengeHostPubKey != null &&
                            !KeyExchange.constantTimeEquals(challengeHostPubKey, hostPubKeyBytes)
                        ) {
                            handshakeDone.set(true)
                            closeSession(ConnectionState.Rejected("Host public key mismatch"))
                            return
                        }
                        val keys: KeyExchange.DerivedHandshakeKeys
                        val transcript: ByteArray
                        var unlockedSharedSecret: ByteArray? = null
                        var unlockedKeysToClear: KeyExchange.DerivedHandshakeKeys? = null
                        try {
                            if (derivedKeys != null && handshakeTranscript != null) {
                                keys = derivedKeys
                                transcript = handshakeTranscript
                            } else {
                                val hostPubKey = KeyExchange.decodePublicKey(hostPubKeyBytes)
                                val sharedSecret = KeyExchange.computeSharedSecret(clientKeyPair, hostPubKey)
                                unlockedSharedSecret = sharedSecret
                                transcript = KeyExchange.buildTranscript(hostPubKeyBytes, clientPubKeyBytes)
                                keys = KeyExchange.deriveHandshakeKeys(sharedSecret, transcript)
                                unlockedKeysToClear = keys
                            }
                            val acceptJson = try {
                                val encrypted = HostServer.fromHex(encAcceptHex)
                                val plain = SessionCrypto.decrypt(encrypted, keys.wrapKey, transcript)
                                ControlJson.parseObject(String(plain, Charsets.UTF_8))
                            } catch (_: Exception) {
                                handshakeDone.set(true)
                                closeSession(ConnectionState.Error("Failed to decrypt session key"))
                                return
                            }
                            val expectedProof = expectedHostProof
                            if (expectedProof != null) {
                                val hostProof = runCatching {
                                    HostServer.fromHex(acceptJson["hostProofHex"] ?: "")
                                }.getOrDefault(ByteArray(0))
                                if (!KeyExchange.constantTimeEquals(expectedProof, hostProof)) {
                                    handshakeDone.set(true)
                                    closeSession(ConnectionState.Rejected("Host authentication failed"))
                                    return
                                }
                            }
                            val assignedId = acceptJson["assignedMemberId"] ?: ""
                            val sessionKeyHex = acceptJson["sessionKeyHex"] ?: ""
                            if (assignedId.isEmpty() || sessionKeyHex.isEmpty()) {
                                handshakeDone.set(true)
                                closeSession(ConnectionState.Error("Incomplete JOIN_ACCEPT payload"))
                                return
                            }
                            assignedMemberId = assignedId
                            sessionKey = HostServer.fromHex(sessionKeyHex)
                            _connectionState.value = ConnectionState.Connected
                            handshakeDone.set(true)
                            scope.launch { readLoop(currentTransport) }
                        } finally {
                            unlockedSharedSecret?.fill(0)
                            unlockedKeysToClear?.wrapKey?.fill(0)
                            unlockedKeysToClear?.authMacKey?.fill(0)
                        }
                    }
                    PacketType.JOIN_REJECT -> {
                        val json = ControlJson.parseObject(String(packet.payload, Charsets.UTF_8))
                        val reason = json["reason"].takeUnless { it.isNullOrEmpty() } ?: "Connection rejected"
                        handshakeDone.set(true)
                        closeSession(ConnectionState.Rejected(reason))
                    }
                    else -> Log.w(TAG, "Unexpected packet during handshake: ${packet.type}")
                }
            }
        } finally {
            handshakeDone.set(true)
            handshakeWatchdog.cancel()
            derivedKeys?.wrapKey?.fill(0)
            derivedKeys?.authMacKey?.fill(0)
            expectedHostProof?.fill(0)
        }
    }

    private suspend fun readLoop(currentTransport: TransportSocket) {
        val inputStream = currentTransport.inputStream
        try {
            while (_connectionState.value == ConnectionState.Connected && !closed.get()) {
                val packet = Packet.readFromStream(inputStream, Packet.MAX_PAYLOAD_BYTES)
                when (packet.type) {
                    PacketType.AUDIO -> {
                        if (!replayWindow.checkAndMark(packet.senderId, packet.sequenceNumber)) {
                            Log.w(TAG, "Dropping replayed audio packet seq=${packet.sequenceNumber} from ${packet.senderId}")
                            continue
                        }
                        _incomingAudioPackets.tryEmit(packet)
                    }
                    PacketType.MEMBER_LIST -> parseMemberList(packet.payload)
                    PacketType.LEAVE -> closeSession(ConnectionState.Disconnected)
                    else -> Log.d(TAG, "Received packet: ${packet.type}")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Log.d(TAG, "Read loop disconnected: ${e.message}")
            if (_connectionState.value == ConnectionState.Connected) {
                closeSession(ConnectionState.Disconnected)
            }
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Malformed or unknown packet received: ${e.message}")
            if (_connectionState.value == ConnectionState.Connected) {
                closeSession(ConnectionState.Disconnected)
            }
        } finally {
            if (!closed.get()) closeSession(null)
        }
    }

    private fun parseMemberList(payload: ByteArray) {
        try {
            _members.value = ControlJson.parseMemberList(String(payload, Charsets.UTF_8))
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing member list", e)
        }
    }

    fun sendAudioPacket(rawAudioFrame: ByteArray) {
        if (_connectionState.value != ConnectionState.Connected) return
        val key = sessionKey ?: return
        val sender = assignedMemberId ?: clientId
        val seq = sequenceNumber.getAndIncrement()
        val aad = SessionCrypto.buildAad(PacketType.AUDIO, sender, seq)
        val encryptedPayload = SessionCrypto.encrypt(rawAudioFrame, key, aad)
        sendPacket(
            Packet(PacketType.AUDIO, sender, sequenceNumber = seq, payload = encryptedPayload)
        )
    }

    fun sendPacket(packet: Packet) {
        if (closed.get() || transport == null) return
        enqueueFrame(packet.type, packet.toByteArray())
    }

    private fun enqueueFrame(type: PacketType, frame: ByteArray): Boolean {
        if (closed.get()) return false
        return outboundQueue.enqueue(type, frame)
    }

    fun leave() {
        if (closed.get()) return
        val sender = assignedMemberId ?: clientId
        enqueueFrame(PacketType.LEAVE, Packet(PacketType.LEAVE, sender).toByteArray())
        outboundQueue.closeForFlush()
        scope.launch {
            withTimeoutOrNull(500L) { writerJob?.join() }
            closeSession(ConnectionState.Disconnected)
        }
    }

    fun disconnect() {
        closeSession(ConnectionState.Disconnected)
    }

    private fun closeSession(nextState: ConnectionState?) {
        if (closed.compareAndSet(false, true)) {
            if (nextState != null) _connectionState.value = nextState
            outboundQueue.closeImmediately()
            writerJob?.cancel()
            replayWindow.clear()
            try {
                transport?.close()
            } catch (e: Exception) {
                Log.e(TAG, "Error closing client socket", e)
            }
            transport = null
            val keyToClear = sessionKey
            sessionKey = null
            clientJob.cancel()
            // Zero sessionKey only after reader/writer coroutines complete.
            clientJob.invokeOnCompletion { keyToClear?.fill(0) }
        }
    }

    companion object {
        private const val TAG = "ClientConnection"
        const val DEFAULT_HANDSHAKE_TIMEOUT_MS: Long = 10_000L

        internal fun forTesting(
            clientId: String,
            clientAlias: String,
            pin: String = "",
            handshakeTimeoutMs: Long = DEFAULT_HANDSHAKE_TIMEOUT_MS,
            transportFactory: suspend () -> TransportSocket
        ): ClientConnection = ClientConnection(
            device = null,
            clientId = clientId,
            clientAlias = clientAlias,
            pin = pin,
            transportFactory = transportFactory,
            handshakeTimeoutMs = handshakeTimeoutMs
        )
    }
}
