package com.example.drive_vc.manager

import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.util.Log
import android.view.KeyEvent
import com.example.drive_vc.audio.AudioMixer
import com.example.drive_vc.audio.MicCapture
import com.example.drive_vc.audio.Speaker
import com.example.drive_vc.ble.DiscoveredRoom
import com.example.drive_vc.ble.DriveVcConstants
import com.example.drive_vc.ble.RoomAdvertiser
import com.example.drive_vc.ble.RoomScanner
import com.example.drive_vc.model.AliasGenerator
import com.example.drive_vc.model.Member
import com.example.drive_vc.model.Packet
import com.example.drive_vc.model.PacketType
import com.example.drive_vc.model.Room
import com.example.drive_vc.security.SessionCrypto
import com.example.drive_vc.service.VoiceRoomForegroundService
import com.example.drive_vc.transport.ClientConnection
import com.example.drive_vc.transport.ConnectionState
import com.example.drive_vc.transport.HostServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class VoiceRoomManager(
    private val context: Context? = null,
    private val roomScanner: RoomScanner = RoomScanner(),
    private val roomAdvertiser: RoomAdvertiser = RoomAdvertiser(),
    private val micCapture: MicCapture = MicCapture(),
    private val speaker: Speaker = Speaker(),
    private val bluetoothAdapter: BluetoothAdapter? = try { BluetoothAdapter.getDefaultAdapter() } catch (e: Throwable) { null }
) {

    private val managerJob = Job()
    private val scope = CoroutineScope(Dispatchers.Main + managerJob)

    private var sessionJob: Job? = null
    private var sessionScope: CoroutineScope? = null

    private var hostServer: HostServer? = null
    private var clientConnection: ClientConnection? = null

    private val sequenceNumber = AtomicLong(0L)

    private val speakingMap = ConcurrentHashMap<String, Long>()
    private var lastSpeakingUpdateMs = 0L

    private val _uiState = MutableStateFlow(
        VoiceRoomUiState(
            userAlias = AliasGenerator.generateAlias(),
            userId = UUID.randomUUID().toString()
        )
    )
    val uiState: StateFlow<VoiceRoomUiState> = _uiState.asStateFlow()

    init {
        // Collect scanner state
        scope.launch {
            roomScanner.discoveredRooms.collect { rooms ->
                _uiState.value = _uiState.value.copy(
                    discoveredRooms = rooms,
                    isScanning = roomScanner.isScanning
                )
            }
        }
    }

    private fun getOrCreateSessionScope(): CoroutineScope {
        if (sessionScope == null) {
            val job = SupervisorJob(managerJob)
            sessionJob = job
            sessionScope = CoroutineScope(Dispatchers.Main + job)
        }
        return sessionScope!!
    }

    fun setCustomUserAlias(alias: String) {
        if (alias.isBlank()) return
        _uiState.value = _uiState.value.copy(userAlias = alias)
    }

    fun setBackgroundScanEnabled(enabled: Boolean) {
        _uiState.value = _uiState.value.copy(backgroundScanEnabled = enabled)
    }

    fun startScanning(lowPower: Boolean = false) {
        if (roomScanner.isScanning) return
        _uiState.value = _uiState.value.copy(
            isScanning = true,
            status = if (_uiState.value.status == RoomSessionStatus.IDLE) RoomSessionStatus.SCANNING else _uiState.value.status,
            errorMessage = null
        )
        roomScanner.startScan(
            lowPower = lowPower,
            onScanFailed = { errorCode ->
                _uiState.value = _uiState.value.copy(
                    isScanning = false,
                    errorMessage = "Scan failed with error code $errorCode"
                )
            }
        )
    }

    fun stopScanning() {
        roomScanner.stopScan()
        _uiState.value = _uiState.value.copy(
            isScanning = false,
            status = if (_uiState.value.status == RoomSessionStatus.SCANNING) RoomSessionStatus.IDLE else _uiState.value.status
        )
    }

    fun hostRoom(
        roomName: String,
        pin: String = "",
        maxMembers: Int = DriveVcConstants.MAX_ROOM_MEMBERS
    ) {
        stopScanning()
        cleanupCurrentSession()

        val currentState = _uiState.value
        val userId = currentState.userId.ifEmpty { UUID.randomUUID().toString() }
        val userAlias = currentState.userAlias.ifEmpty { AliasGenerator.generateAlias() }

        val hostMember = Member(
            id = userId,
            alias = userAlias,
            isHost = true
        )

        val newRoom = Room(
            id = "room_" + UUID.randomUUID().toString().take(8),
            name = roomName,
            hostId = userId,
            hostAlias = userAlias,
            isLocked = pin.isNotEmpty(),
            maxMembers = maxMembers,
            members = listOf(hostMember)
        )

        val server = HostServer(newRoom, roomPin = pin)
        hostServer = server
        server.startServer()

        roomAdvertiser.startAdvertising(
            room = newRoom,
            onSuccess = {
                Log.d(TAG, "Successfully started advertising room: ${newRoom.name}")
            },
            onFailure = { errorCode ->
                val reason = RoomAdvertiser.getErrorMessage(errorCode)
                _uiState.value = _uiState.value.copy(
                    errorMessage = "Failed to broadcast room: $reason"
                )
            }
        )

        _uiState.value = _uiState.value.copy(
            status = RoomSessionStatus.HOSTING,
            role = RoomRole.HOST,
            currentRoom = newRoom,
            userId = userId,
            userAlias = userAlias,
            members = listOf(hostMember),
            errorMessage = null
        )

        // Observe host members within session scope
        getOrCreateSessionScope().launch {
            server.members.collect { membersList ->
                _uiState.value = _uiState.value.copy(members = membersList)
                if (membersList.size > 1) {
                    roomAdvertiser.updateRoom(newRoom.copy(members = membersList))
                }
            }
        }

        startAudioPipelineForHost(server)
        context?.let {
            try {
                VoiceRoomForegroundService.startService(it)
            } catch (e: Exception) {
                Log.w(TAG, "Service start skipped in non-Android/test context", e)
            }
        }
    }

    fun joinRoom(discoveredRoom: DiscoveredRoom, pin: String = "") {
        if (discoveredRoom.room.isLocked && pin.isEmpty()) {
            _uiState.value = _uiState.value.copy(
                pinPrompt = PinAuthPrompt(discoveredRoom = discoveredRoom)
            )
            return
        }

        stopScanning()
        cleanupCurrentSession()

        val currentState = _uiState.value
        val userId = currentState.userId.ifEmpty { UUID.randomUUID().toString() }
        val userAlias = currentState.userAlias.ifEmpty { AliasGenerator.generateAlias() }

        val device = bluetoothAdapter?.getRemoteDevice(discoveredRoom.deviceAddress)
        if (device == null) {
            _uiState.value = _uiState.value.copy(
                status = RoomSessionStatus.ERROR,
                errorMessage = "Invalid Bluetooth device address: ${discoveredRoom.deviceAddress}"
            )
            return
        }

        val client = ClientConnection(
            device = device,
            clientId = userId,
            clientAlias = userAlias,
            pin = pin
        )
        clientConnection = client

        _uiState.value = _uiState.value.copy(
            status = RoomSessionStatus.CONNECTING,
            role = RoomRole.CLIENT,
            currentRoom = discoveredRoom.room,
            userId = userId,
            userAlias = userAlias,
            pinPrompt = null,
            errorMessage = null
        )

        val sessionScope = getOrCreateSessionScope()

        // Observe connection state
        sessionScope.launch {
            client.connectionState.collect { state ->
                when (state) {
                    is ConnectionState.Connecting -> {
                        _uiState.value = _uiState.value.copy(status = RoomSessionStatus.CONNECTING)
                    }
                    is ConnectionState.Authenticating -> {
                        _uiState.value = _uiState.value.copy(status = RoomSessionStatus.AUTHENTICATING)
                    }
                    is ConnectionState.Connected -> {
                        _uiState.value = _uiState.value.copy(status = RoomSessionStatus.CONNECTED)
                        startAudioPipelineForClient(client)
                        context?.let {
                            try {
                                VoiceRoomForegroundService.startService(it)
                            } catch (e: Exception) {
                                Log.w(TAG, "Service start skipped in non-Android/test context", e)
                            }
                        }
                    }
                    is ConnectionState.Rejected -> {
                        if (state.reason.contains("PIN", ignoreCase = true) ||
                            state.reason.contains("attempts", ignoreCase = true)
                        ) {
                            _uiState.value = _uiState.value.copy(
                                status = RoomSessionStatus.IDLE,
                                pinPrompt = PinAuthPrompt(
                                    discoveredRoom = discoveredRoom,
                                    errorMessage = state.reason
                                )
                            )
                        } else {
                            _uiState.value = _uiState.value.copy(
                                status = RoomSessionStatus.ERROR,
                                errorMessage = state.reason
                            )
                            context?.let {
                                try {
                                    VoiceRoomForegroundService.stopService(it)
                                } catch (e: Exception) {
                                    Log.w(TAG, "Service stop skipped in non-Android/test context", e)
                                }
                            }
                        }
                    }
                    is ConnectionState.Error -> {
                        _uiState.value = _uiState.value.copy(
                            status = RoomSessionStatus.ERROR,
                            errorMessage = state.message
                        )
                        context?.let {
                            try {
                                VoiceRoomForegroundService.stopService(it)
                            } catch (e: Exception) {
                                Log.w(TAG, "Service stop skipped in non-Android/test context", e)
                            }
                        }
                    }
                    is ConnectionState.Disconnected -> {
                        if (_uiState.value.status == RoomSessionStatus.CONNECTED ||
                            _uiState.value.status == RoomSessionStatus.CONNECTING ||
                            _uiState.value.status == RoomSessionStatus.AUTHENTICATING
                        ) {
                            _uiState.value = _uiState.value.copy(
                                status = RoomSessionStatus.DISCONNECTED
                            )
                            context?.let {
                                try {
                                    VoiceRoomForegroundService.stopService(it)
                                } catch (e: Exception) {
                                    Log.w(TAG, "Service stop skipped in non-Android/test context", e)
                                }
                            }
                        }
                    }
                }
            }
        }

        // Observe client member list
        sessionScope.launch {
            client.members.collect { membersList ->
                _uiState.value = _uiState.value.copy(members = membersList)
            }
        }

        client.connect()
    }

    fun submitPin(pin: String) {
        val prompt = _uiState.value.pinPrompt ?: return
        joinRoom(prompt.discoveredRoom, pin)
    }

    fun cancelPinPrompt() {
        _uiState.value = _uiState.value.copy(
            pinPrompt = null,
            status = RoomSessionStatus.IDLE
        )
    }

    fun leaveRoom() {
        cleanupCurrentSession()
        context?.let {
            try {
                VoiceRoomForegroundService.stopService(it)
            } catch (e: Exception) {
                Log.w(TAG, "Service stop skipped in non-Android/test context", e)
            }
        }
        _uiState.value = _uiState.value.copy(
            status = RoomSessionStatus.IDLE,
            role = RoomRole.NONE,
            currentRoom = null,
            members = emptyList(),
            isMuted = false,
            isPttPressed = false,
            pttState = PttState.LISTENING,
            pinPrompt = null,
            errorMessage = null
        )
    }

    fun setMuted(muted: Boolean) {
        val newPttState = when {
            muted -> PttState.MUTED
            _uiState.value.isPttPressed -> PttState.TALKING
            else -> PttState.LISTENING
        }
        _uiState.value = _uiState.value.copy(
            isMuted = muted,
            pttState = newPttState
        )
        micCapture.setMuted(muted || !_uiState.value.isPttPressed)
    }

    fun toggleMute() {
        setMuted(!_uiState.value.isMuted)
    }

    fun setPttPressed(pressed: Boolean) {
        val isMuted = _uiState.value.isMuted
        val newPttState = when {
            isMuted -> PttState.MUTED
            pressed -> PttState.TALKING
            else -> PttState.LISTENING
        }
        _uiState.value = _uiState.value.copy(
            isPttPressed = pressed,
            pttState = newPttState
        )
        micCapture.setMuted(isMuted || !pressed)
    }

    fun togglePtt() {
        setPttPressed(!_uiState.value.isPttPressed)
    }

    fun handleKeyEvent(event: KeyEvent): Boolean {
        return PttKeyHandler.handleKeyEvent(event, this)
    }

    fun resetError() {
        _uiState.value = _uiState.value.copy(errorMessage = null)
    }

    private fun startAudioPipelineForHost(server: HostServer) {
        micCapture.onAudioCaptured = { rawAudioFrame ->
            val currentState = _uiState.value
            if (currentState.pttState == PttState.TALKING) {
                val key = server.sessionKey
                val seq = sequenceNumber.getAndIncrement()
                val aad = SessionCrypto.buildAad(PacketType.AUDIO, currentState.userId, seq)
                val encryptedPayload = SessionCrypto.encrypt(rawAudioFrame, key, aad)
                val packet = Packet(
                    type = PacketType.AUDIO,
                    senderId = currentState.userId,
                    sequenceNumber = seq,
                    payload = encryptedPayload
                )
                server.broadcastPacket(packet)
            }
        }
        micCapture.startRecording()
        speaker.start()

        getOrCreateSessionScope().launch {
            server.incomingAudioPackets.collect { packet ->
                val currentState = _uiState.value
                if (packet.senderId != currentState.userId) {
                    try {
                        val aad = SessionCrypto.buildAad(packet.type, packet.senderId, packet.sequenceNumber)
                        val decryptedFrame = SessionCrypto.decrypt(packet.payload, server.sessionKey, aad)
                        speaker.playAudioFrame(decryptedFrame)
                        markMemberSpeaking(packet.senderId)
                    } catch (e: Exception) {
                        Log.e(TAG, "Error decrypting audio on host", e)
                    }
                }
            }
        }
    }

    private fun startAudioPipelineForClient(client: ClientConnection) {
        micCapture.onAudioCaptured = { rawAudioFrame ->
            val currentState = _uiState.value
            if (currentState.pttState == PttState.TALKING) {
                client.sendAudioPacket(rawAudioFrame)
            }
        }
        micCapture.startRecording()
        speaker.start()

        getOrCreateSessionScope().launch {
            client.incomingAudioPackets.collect { packet ->
                val currentState = _uiState.value
                val selfId = client.assignedMemberId ?: currentState.userId
                if (packet.senderId != selfId) {
                    val key = client.sessionKey
                    if (key != null) {
                        try {
                            val aad = SessionCrypto.buildAad(packet.type, packet.senderId, packet.sequenceNumber)
                            val decryptedFrame = SessionCrypto.decrypt(packet.payload, key, aad)
                            speaker.playAudioFrame(decryptedFrame)
                            markMemberSpeaking(packet.senderId)
                        } catch (e: Exception) {
                            Log.e(TAG, "Error decrypting audio on client", e)
                        }
                    }
                }
            }
        }
    }

    private fun markMemberSpeaking(senderId: String) {
        val now = System.currentTimeMillis()
        speakingMap[senderId] = now

        // Throttle UI updates to max 10 Hz (once per 100ms)
        if (now - lastSpeakingUpdateMs < 100L) return

        val currentMembers = _uiState.value.members
        var hasChanges = false
        val updatedMembers = currentMembers.map { member ->
            val lastTime = speakingMap[member.id] ?: 0L
            val isSpeakingNow = (now - lastTime) < 600L
            if (member.isSpeaking != isSpeakingNow) {
                hasChanges = true
                member.copy(isSpeaking = isSpeakingNow)
            } else {
                member
            }
        }
        if (hasChanges) {
            lastSpeakingUpdateMs = now
            _uiState.value = _uiState.value.copy(members = updatedMembers)
        }
    }

    private fun cleanupCurrentSession() {
        sessionJob?.cancel()
        sessionJob = null
        sessionScope = null
        speakingMap.clear()

        micCapture.stopRecording()
        speaker.stop()
        roomAdvertiser.stopAdvertising()
        hostServer?.stopServer()
        hostServer = null

        clientConnection?.leave()
        clientConnection?.disconnect()
        clientConnection = null
    }

    companion object {
        private const val TAG = "VoiceRoomManager"

        @Volatile
        private var INSTANCE: VoiceRoomManager? = null

        fun getInstance(context: Context): VoiceRoomManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: VoiceRoomManager(context.applicationContext).also { INSTANCE = it }
            }
        }

        fun setInstanceForTesting(manager: VoiceRoomManager?) {
            INSTANCE = manager
        }
    }
}
