package com.example.drive_vc.manager

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.util.Log
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import com.example.drive_vc.audio.AudioMixer
import com.example.drive_vc.audio.MicCapture
import com.example.drive_vc.audio.Speaker
import com.example.drive_vc.ble.ClassicMacResolver
import com.example.drive_vc.ble.DiscoveredRoom
import com.example.drive_vc.ble.DriveVcConstants
import com.example.drive_vc.ble.RoomAdvertiser
import com.example.drive_vc.ble.RoomConnectPlanner
import com.example.drive_vc.ble.RoomScanner
import com.example.drive_vc.ble.RoomTransport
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class VoiceRoomManager(
    private val context: Context? = null,
    private val roomScanner: RoomScanner = RoomScanner(),
    private val roomAdvertiser: RoomAdvertiser = RoomAdvertiser(context = context),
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
    private var lastScanLowPower: Boolean = false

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
            sessionScope = CoroutineScope(Dispatchers.Default + job)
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
        lastScanLowPower = lowPower

        val adapter = bluetoothAdapter
        if (adapter == null) {
            _uiState.value = _uiState.value.copy(
                isScanning = false,
                requestEnableBluetooth = false,
                errorMessage = "Bluetooth is not available on this device. BLE scanning requires Bluetooth hardware."
            )
            return
        }
        if (!adapter.isEnabled) {
            _uiState.value = _uiState.value.copy(
                isScanning = false,
                requestEnableBluetooth = true,
                errorMessage = "Bluetooth is turned off. Turn on Bluetooth to scan for nearby rooms."
            )
            return
        }

        val locationBlocker = legacyBleScanLocationBlocker()
        if (locationBlocker != null) {
            _uiState.value = _uiState.value.copy(
                isScanning = false,
                requestEnableBluetooth = false,
                errorMessage = locationBlocker
            )
            return
        }

        _uiState.value = _uiState.value.copy(
            isScanning = true,
            status = if (_uiState.value.status == RoomSessionStatus.IDLE) RoomSessionStatus.SCANNING else _uiState.value.status,
            errorMessage = null,
            requestEnableBluetooth = false
        )
        roomScanner.startScan(
            lowPower = lowPower,
            onScanFailed = { errorCode ->
                _uiState.value = _uiState.value.copy(
                    isScanning = false,
                    errorMessage = RoomScanner.getErrorMessage(errorCode)
                )
            }
        )
    }

    fun consumeBluetoothEnableRequest() {
        if (_uiState.value.requestEnableBluetooth) {
            _uiState.value = _uiState.value.copy(requestEnableBluetooth = false)
        }
    }

    fun onBluetoothEnableResult(enabled: Boolean) {
        consumeBluetoothEnableRequest()
        if (enabled) {
            startScanning(lowPower = lastScanLowPower)
        }
    }

    /**
     * On Android 11 (API 30) and lower, BLE scans return empty results unless
     * ACCESS_FINE_LOCATION is granted and Location Services are enabled.
     */
    private fun legacyBleScanLocationBlocker(): String? {
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.R) return null
        val ctx = context ?: return null

        val fineGranted = ContextCompat.checkSelfPermission(
            ctx,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!fineGranted) {
            return "Location permission is required to scan for nearby rooms on this Android version. Grant ACCESS_FINE_LOCATION and try again."
        }

        val locationManager = ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val locationEnabled = when {
            locationManager == null -> false
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> locationManager.isLocationEnabled
            else -> locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
        if (!locationEnabled) {
            return "Location Services are turned off. Enable Location to scan for nearby rooms on this Android version."
        }
        return null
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
        val started = server.startServer()
        if (!started && bluetoothAdapter != null) {
            hostServer = null
            _uiState.value = _uiState.value.copy(
                status = RoomSessionStatus.ERROR,
                role = RoomRole.NONE,
                currentRoom = null,
                members = emptyList(),
                errorMessage = "Bluetooth is off or unavailable. Enable Bluetooth to host a room."
            )
            return
        }

        val hostedRoom = newRoom.copy(
            hostBluetoothAddress = ClassicMacResolver.resolve(bluetoothAdapter, context).orEmpty(),
            l2capPsm = server.l2capPsm
        )

        roomAdvertiser.startAdvertising(
            room = hostedRoom,
            onSuccess = {
                Log.d(TAG, "Successfully started advertising room: ${hostedRoom.name}")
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
            currentRoom = hostedRoom,
            userId = userId,
            userAlias = userAlias,
            members = listOf(hostMember),
            errorMessage = null
        )

        // Observe host members within session scope
        getOrCreateSessionScope().launch {
            server.members.collect { membersList ->
                _uiState.value = _uiState.value.copy(members = mergeMemberSpeaking(membersList))
                if (membersList.size > 1) {
                    roomAdvertiser.updateRoom(hostedRoom.copy(members = membersList))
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
        val liveRoom = roomScanner.findLiveRoom(discoveredRoom)
        if (liveRoom == null) {
            _uiState.value = _uiState.value.copy(
                status = RoomSessionStatus.ERROR,
                role = RoomRole.NONE,
                currentRoom = null,
                pinPrompt = null,
                errorMessage = "This room is no longer available. It may have closed or gone out of range."
            )
            return
        }

        if (liveRoom.room.isLocked && pin.isEmpty()) {
            _uiState.value = _uiState.value.copy(
                pinPrompt = PinAuthPrompt(discoveredRoom = liveRoom)
            )
            return
        }

        stopScanning()
        cleanupCurrentSession()

        val currentState = _uiState.value
        val userId = currentState.userId.ifEmpty { UUID.randomUUID().toString() }
        val userAlias = currentState.userAlias.ifEmpty { AliasGenerator.generateAlias() }

        val connectPlan = RoomConnectPlanner.plan(liveRoom)
        if (connectPlan == null) {
            _uiState.value = _uiState.value.copy(
                status = RoomSessionStatus.ERROR,
                errorMessage = "This room did not advertise an L2CAP channel or a Classic Bluetooth address."
            )
            return
        }

        val device = try {
            if (connectPlan.transport == RoomTransport.L2CAP) {
                liveRoom.bleDevice
                    ?: bluetoothAdapter?.getRemoteDevice(connectPlan.deviceAddress)
            } else {
                bluetoothAdapter?.getRemoteDevice(connectPlan.deviceAddress)
            }
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "Invalid Bluetooth address ${connectPlan.deviceAddress}", e)
            null
        }
        if (device == null) {
            _uiState.value = _uiState.value.copy(
                status = RoomSessionStatus.ERROR,
                errorMessage = "Invalid Bluetooth device address: ${connectPlan.deviceAddress}"
            )
            return
        }

        val client = ClientConnection(
            device = device,
            clientId = userId,
            clientAlias = userAlias,
            pin = pin,
            l2capPsm = connectPlan.l2capPsm,
            preferredTransport = connectPlan.transport
        )
        clientConnection = client

        _uiState.value = _uiState.value.copy(
            status = RoomSessionStatus.CONNECTING,
            role = RoomRole.CLIENT,
            currentRoom = liveRoom.room,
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
                        val assignedId = client.assignedMemberId
                        _uiState.value = _uiState.value.copy(
                            status = RoomSessionStatus.CONNECTED,
                            userId = assignedId ?: _uiState.value.userId
                        )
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
                _uiState.value = _uiState.value.copy(members = mergeMemberSpeaking(membersList))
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
            isOpenMic = false,
            isDeafened = false,
            pttState = PttState.LISTENING,
            pinPrompt = null,
            errorMessage = null
        )
    }

    fun setMuted(muted: Boolean) {
        val transmitting = !muted && (_uiState.value.isOpenMic || _uiState.value.isPttPressed)
        val newPttState = when {
            muted -> PttState.MUTED
            transmitting -> PttState.TALKING
            else -> PttState.LISTENING
        }
        _uiState.value = _uiState.value.copy(
            isMuted = muted,
            pttState = newPttState
        )
        micCapture.setMuted(!transmitting)
    }

    fun toggleMute() {
        setMuted(!_uiState.value.isMuted)
    }

    fun setPttPressed(pressed: Boolean) {
        if (_uiState.value.isOpenMic && pressed) {
            return
        }
        val isMuted = _uiState.value.isMuted
        val transmitting = !isMuted && (_uiState.value.isOpenMic || pressed)
        val newPttState = when {
            isMuted -> PttState.MUTED
            transmitting -> PttState.TALKING
            else -> PttState.LISTENING
        }
        _uiState.value = _uiState.value.copy(
            isPttPressed = pressed && !_uiState.value.isOpenMic,
            pttState = newPttState
        )
        micCapture.setMuted(!transmitting)
    }

    fun setOpenMic(enabled: Boolean) {
        val isMuted = _uiState.value.isMuted
        val transmitting = enabled && !isMuted
        _uiState.value = _uiState.value.copy(
            isOpenMic = enabled,
            isPttPressed = if (enabled) false else _uiState.value.isPttPressed,
            pttState = when {
                isMuted -> PttState.MUTED
                transmitting || (!enabled && _uiState.value.isPttPressed && !isMuted) -> PttState.TALKING
                else -> PttState.LISTENING
            }
        )
        micCapture.setMuted(isMuted || (!enabled && !_uiState.value.isPttPressed))
    }

    fun toggleOpenMic() {
        setOpenMic(!_uiState.value.isOpenMic)
    }

    fun setDeafened(deafened: Boolean) {
        _uiState.value = _uiState.value.copy(isDeafened = deafened)
        speaker.setVolume(if (deafened) 0.0f else 1.0f)
    }

    fun toggleDeafen() {
        setDeafened(!_uiState.value.isDeafened)
    }

    fun togglePtt() {
        setPttPressed(!_uiState.value.isPttPressed)
    }

    fun handleKeyEvent(event: KeyEvent): Boolean {
        return PttKeyHandler.handleKeyEvent(event, this)
    }

    fun resetError() {
        _uiState.value = _uiState.value.copy(
            errorMessage = null,
            requestEnableBluetooth = false
        )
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
                markMemberSpeaking(currentState.userId)
            }
        }
        micCapture.setMuted(true)
        micCapture.startRecording()
        speaker.start()
        speaker.setVolume(if (_uiState.value.isDeafened) 0.0f else 1.0f)
        startSpeakingDecayLoop()

        getOrCreateSessionScope().launch(Dispatchers.IO) {
            server.incomingAudioPackets.collect { packet ->
                val currentState = _uiState.value
                if (packet.senderId != currentState.userId) {
                    try {
                        val aad = SessionCrypto.buildAad(packet.type, packet.senderId, packet.sequenceNumber)
                        val decryptedFrame = SessionCrypto.decrypt(packet.payload, server.sessionKey, aad)
                        if (!currentState.isDeafened) {
                            speaker.playAudioFrame(decryptedFrame)
                        }
                        withContext(Dispatchers.Default) {
                            markMemberSpeaking(packet.senderId)
                        }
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
                markMemberSpeaking(client.assignedMemberId ?: currentState.userId)
            }
        }
        micCapture.setMuted(true)
        micCapture.startRecording()
        speaker.start()
        speaker.setVolume(if (_uiState.value.isDeafened) 0.0f else 1.0f)
        startSpeakingDecayLoop()

        getOrCreateSessionScope().launch(Dispatchers.IO) {
            client.incomingAudioPackets.collect { packet ->
                val currentState = _uiState.value
                val selfId = client.assignedMemberId ?: currentState.userId
                if (packet.senderId != selfId) {
                    val key = client.sessionKey
                    if (key != null) {
                        try {
                            val aad = SessionCrypto.buildAad(packet.type, packet.senderId, packet.sequenceNumber)
                            val decryptedFrame = SessionCrypto.decrypt(packet.payload, key, aad)
                            if (!currentState.isDeafened) {
                                speaker.playAudioFrame(decryptedFrame)
                            }
                            withContext(Dispatchers.Default) {
                                markMemberSpeaking(packet.senderId)
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Error decrypting audio on client", e)
                        }
                    }
                }
            }
        }
    }

    private fun startSpeakingDecayLoop() {
        getOrCreateSessionScope().launch {
            while (isActive) {
                delay(200L)
                refreshSpeakingMembers(force = true)
            }
        }
    }

    private fun mergeMemberSpeaking(membersList: List<Member>): List<Member> {
        val speakingIds = _uiState.value.members.filter { it.isSpeaking }.map { it.id }.toSet()
        if (speakingIds.isEmpty()) return membersList
        return membersList.map { member ->
            if (member.id in speakingIds) member.copy(isSpeaking = true) else member
        }
    }

    private fun markMemberSpeaking(senderId: String) {
        val now = System.currentTimeMillis()
        speakingMap[senderId] = now

        // Throttle UI updates to max 10 Hz (once per 100ms)
        if (now - lastSpeakingUpdateMs < 100L) return
        refreshSpeakingMembers(force = false)
    }

    private fun refreshSpeakingMembers(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastSpeakingUpdateMs < 100L) return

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
        clientConnection = null
        speaker.setVolume(1.0f)
        micCapture.setMuted(true)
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
