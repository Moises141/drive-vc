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
import com.example.drive_vc.security.PinAuth
import com.example.drive_vc.security.SessionCrypto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

class HostServer(
    val room: Room,
    private val roomPin: String = "",
    private val bluetoothAdapter: BluetoothAdapter? = try { BluetoothAdapter.getDefaultAdapter() } catch (e: Throwable) { null }
) {

    private var serverSocket: BluetoothServerSocket? = null
    private var isRunning = false
    private val serverJob = Job()
    private val scope = CoroutineScope(Dispatchers.IO + serverJob)

    val sessionKey: ByteArray = SessionCrypto.generateSessionKey()

    private val connectedClients = ConcurrentHashMap<String, ClientHandler>()

    private val _members = MutableStateFlow<List<Member>>(listOf(
        Member(
            id = room.hostId,
            alias = room.hostAlias,
            bluetoothAddress = room.hostBluetoothAddress,
            isHost = true
        )
    ))
    val members: StateFlow<List<Member>> = _members.asStateFlow()

    private val _incomingAudioPackets = MutableSharedFlow<Packet>(extraBufferCapacity = 64)
    val incomingAudioPackets: SharedFlow<Packet> = _incomingAudioPackets.asSharedFlow()

    @SuppressLint("MissingPermission")
    fun startServer() {
        if (isRunning) return
        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled) {
            Log.e(TAG, "Bluetooth adapter not available or disabled")
            return
        }

        isRunning = true
        scope.launch {
            try {
                serverSocket = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    try {
                        bluetoothAdapter.listenUsingInsecureL2capChannel()
                    } catch (e: Exception) {
                        Log.w(TAG, "L2CAP socket failed, falling back to RFCOMM", e)
                        bluetoothAdapter.listenUsingRfcommWithServiceRecord(
                            "Drive_VC_Audio", DriveVcConstants.RFCOMM_UUID
                        )
                    }
                } else {
                    bluetoothAdapter.listenUsingRfcommWithServiceRecord(
                        "Drive_VC_Audio", DriveVcConstants.RFCOMM_UUID
                    )
                }

                Log.d(TAG, "HostServer listening for client connections...")
                while (isRunning) {
                    val socket = try {
                        serverSocket?.accept()
                    } catch (e: IOException) {
                        if (!isRunning) break
                        Log.e(TAG, "Server socket accept failed", e)
                        null
                    }

                    if (socket != null) {
                        handleNewSocket(socket)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error in HostServer listen loop", e)
            } finally {
                stopServer()
            }
        }
    }

    private fun handleNewSocket(socket: BluetoothSocket) {
        val clientHandler = ClientHandler(socket)
        scope.launch {
            clientHandler.runHandler()
        }
    }

    fun stopServer() {
        isRunning = false
        try {
            serverSocket?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Error closing server socket", e)
        }
        serverSocket = null

        connectedClients.values.forEach { it.close() }
        connectedClients.clear()
        serverJob.cancel()
    }

    fun broadcastPacket(packet: Packet, excludeClientId: String? = null) {
        connectedClients.forEach { (clientId, handler) ->
            if (clientId != excludeClientId) {
                handler.sendPacket(packet)
            }
        }
    }

    private fun updateAndBroadcastMemberList() {
        val currentMemberList = _members.value
        val jsonArray = JSONArray()
        currentMemberList.forEach { m ->
            val obj = JSONObject()
            obj.put("id", m.id)
            obj.put("alias", m.alias)
            obj.put("address", m.bluetoothAddress)
            obj.put("isHost", m.isHost)
            obj.put("isMuted", m.isMuted)
            obj.put("isSpeaking", m.isSpeaking)
            jsonArray.put(obj)
        }

        val packet = Packet(
            type = PacketType.MEMBER_LIST,
            senderId = room.hostId,
            payload = jsonArray.toString().toByteArray(Charsets.UTF_8)
        )
        broadcastPacket(packet)
    }

    private inner class ClientHandler(private val socket: BluetoothSocket) {
        private var clientId: String = ""
        private var clientAlias: String = ""
        private var isHandshakeDone = false

        fun sendPacket(packet: Packet) {
            try {
                packet.writeToStream(socket.outputStream)
            } catch (e: Exception) {
                Log.e(TAG, "Error sending packet to client $clientId", e)
                close()
            }
        }

        suspend fun runHandler() {
            try {
                val inputStream = socket.inputStream
                while (isRunning) {
                    val packet = Packet.readFromStream(inputStream)
                    if (!isHandshakeDone) {
                        handleHandshake(packet)
                    } else {
                        handlePacket(packet)
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "Client $clientId disconnected: ${e.message}")
            } finally {
                onClientDisconnected()
            }
        }

        private fun handleHandshake(packet: Packet) {
            if (packet.type != PacketType.JOIN_REQUEST && packet.type != PacketType.AUTH_RESPONSE) {
                sendReject("Invalid handshake sequence")
                return
            }

            if (packet.type == PacketType.JOIN_REQUEST) {
                val jsonStr = String(packet.payload, Charsets.UTF_8)
                val json = JSONObject(jsonStr)
                clientId = json.optString("clientId", packet.senderId)
                clientAlias = json.optString("clientAlias", "Unknown")

                // Check capacity
                if (_members.value.size >= room.maxMembers) {
                    sendReject("Room is full")
                    return
                }

                if (room.isLocked) {
                    // Send auth challenge
                    val salt = PinAuth.generateSalt()
                    val challenge = PinAuth.generateChallenge()

                    val payloadObj = JSONObject()
                    payloadObj.put("salt", toHex(salt))
                    payloadObj.put("challenge", toHex(challenge))

                    // Store pending auth in temporary state
                    pendingAuths[clientId] = PendingAuth(salt, challenge)

                    val challengePacket = Packet(
                        type = PacketType.AUTH_CHALLENGE,
                        senderId = room.hostId,
                        payload = payloadObj.toString().toByteArray(Charsets.UTF_8)
                    )
                    sendPacket(challengePacket)
                    return
                } else {
                    acceptClient()
                }
            } else if (packet.type == PacketType.AUTH_RESPONSE) {
                val pending = pendingAuths.remove(clientId)
                if (pending == null) {
                    sendReject("No pending challenge found")
                    return
                }

                val jsonStr = String(packet.payload, Charsets.UTF_8)
                val json = JSONObject(jsonStr)
                val clientHmac = fromHex(json.optString("hmac", ""))

                val authResult = PinAuth.authenticate(
                    clientId = clientId,
                    pin = roomPin,
                    salt = pending.salt,
                    challenge = pending.challenge,
                    clientHmac = clientHmac
                )

                when (authResult) {
                    is PinAuth.AuthResult.Success -> {
                        acceptClient()
                    }
                    is PinAuth.AuthResult.Failed -> {
                        sendReject("Invalid PIN. ${authResult.attemptsLeft} attempts remaining.")
                    }
                    is PinAuth.AuthResult.Blocked -> {
                        val mins = (authResult.remainingMs / 1000) / 60
                        sendReject("Too many failed attempts. Blocked for $mins minute(s).")
                    }
                }
            }
        }

        private fun acceptClient() {
            isHandshakeDone = true
            connectedClients[clientId] = this

            val newMember = Member(
                id = clientId,
                alias = clientAlias,
                bluetoothAddress = socket.remoteDevice?.address ?: "",
                isHost = false
            )

            _members.value = _members.value + newMember

            // Send JOIN_ACCEPT with sessionKey
            val acceptObj = JSONObject()
            acceptObj.put("assignedMemberId", clientId)
            acceptObj.put("sessionKeyHex", toHex(sessionKey))

            val acceptPacket = Packet(
                type = PacketType.JOIN_ACCEPT,
                senderId = room.hostId,
                payload = acceptObj.toString().toByteArray(Charsets.UTF_8)
            )
            sendPacket(acceptPacket)

            // Broadcast updated member list
            updateAndBroadcastMemberList()
        }

        private fun sendReject(reason: String) {
            val rejectObj = JSONObject()
            rejectObj.put("reason", reason)
            val rejectPacket = Packet(
                type = PacketType.JOIN_REJECT,
                senderId = room.hostId,
                payload = rejectObj.toString().toByteArray(Charsets.UTF_8)
            )
            sendPacket(rejectPacket)
            close()
        }

        private fun handlePacket(packet: Packet) {
            when (packet.type) {
                PacketType.AUDIO -> {
                    // Star topology relay: broadcast audio packet to all other clients
                    broadcastPacket(packet, excludeClientId = clientId)
                    _incomingAudioPackets.tryEmit(packet)
                }
                PacketType.LEAVE -> {
                    close()
                }
                else -> {
                    // Other control packets
                    broadcastPacket(packet, excludeClientId = clientId)
                }
            }
        }

        private fun onClientDisconnected() {
            if (clientId.isNotEmpty()) {
                connectedClients.remove(clientId)
                _members.value = _members.value.filter { it.id != clientId }
                updateAndBroadcastMemberList()
            }
            close()
        }

        fun close() {
            try {
                socket.close()
            } catch (e: Exception) {
                Log.e(TAG, "Error closing client socket", e)
            }
        }
    }

    private data class PendingAuth(val salt: ByteArray, val challenge: ByteArray)
    private val pendingAuths = ConcurrentHashMap<String, PendingAuth>()

    companion object {
        private const val TAG = "HostServer"

        fun toHex(bytes: ByteArray): String {
            return bytes.joinToString("") { "%02x".format(it) }
        }

        fun fromHex(hex: String): ByteArray {
            val len = hex.length
            val data = ByteArray(len / 2)
            var i = 0
            while (i < len) {
                data[i / 2] = ((Character.digit(hex[i], 16) shl 4) + Character.digit(hex[i + 1], 16)).toByte()
                i += 2
            }
            return data
        }
    }
}
