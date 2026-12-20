package com.example.drive_vc.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.Build
import android.util.Log
import com.example.drive_vc.ble.DriveVcConstants
import com.example.drive_vc.model.Member
import com.example.drive_vc.model.Packet
import com.example.drive_vc.model.PacketType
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

sealed class ConnectionState {
    object Disconnected : ConnectionState()
    object Connecting : ConnectionState()
    object Authenticating : ConnectionState()
    object Connected : ConnectionState()
    data class Rejected(val reason: String) : ConnectionState()
    data class Error(val message: String) : ConnectionState()
}

class ClientConnection(
    private val device: BluetoothDevice,
    private val clientId: String,
    private val clientAlias: String,
    private val pin: String = ""
) {

    private var socket: BluetoothSocket? = null
    private val clientJob = Job()
    private val scope = CoroutineScope(Dispatchers.IO + clientJob)

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _members = MutableStateFlow<List<Member>>(emptyList())
    val members: StateFlow<List<Member>> = _members.asStateFlow()

    private val _incomingAudioPackets = MutableSharedFlow<Packet>(extraBufferCapacity = 64)
    val incomingAudioPackets: SharedFlow<Packet> = _incomingAudioPackets.asSharedFlow()

    var sessionKey: ByteArray? = null
        private set

    private var sequenceNumber = 0L

    @SuppressLint("MissingPermission")
    fun connect() {
        if (_connectionState.value == ConnectionState.Connecting ||
            _connectionState.value == ConnectionState.Connected
        ) {
            return
        }

        _connectionState.value = ConnectionState.Connecting
        scope.launch {
            try {
                socket = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    try {
                        device.createInsecureL2capChannel(0) // dynamic channel
                    } catch (e: Exception) {
                        Log.w(TAG, "L2CAP connection failed, falling back to RFCOMM", e)
                        device.createRfcommSocketToServiceRecord(DriveVcConstants.RFCOMM_UUID)
                    }
                } else {
                    device.createRfcommSocketToServiceRecord(DriveVcConstants.RFCOMM_UUID)
                }

                socket?.connect()
                Log.d(TAG, "Connected Bluetooth socket to device ${device.address}")

                executeHandshake()
            } catch (e: Exception) {
                Log.e(TAG, "Error connecting to device", e)
                _connectionState.value = ConnectionState.Error(e.message ?: "Connection failed")
                disconnect()
            }
        }
    }

    private fun executeHandshake() {
        val currentSocket = socket ?: return
        val inputStream = currentSocket.inputStream
        val outputStream = currentSocket.outputStream

        // 1. Send JOIN_REQUEST
        val joinObj = JSONObject()
        joinObj.put("clientId", clientId)
        joinObj.put("clientAlias", clientAlias)

        val joinPacket = Packet(
            type = PacketType.JOIN_REQUEST,
            senderId = clientId,
            payload = joinObj.toString().toByteArray(Charsets.UTF_8)
        )
        joinPacket.writeToStream(outputStream)

        // 2. Read response loop
        var isHandshakeFinished = false
        while (!isHandshakeFinished) {
            val packet = Packet.readFromStream(inputStream)
            when (packet.type) {
                PacketType.AUTH_CHALLENGE -> {
                    _connectionState.value = ConnectionState.Authenticating
                    val jsonStr = String(packet.payload, Charsets.UTF_8)
                    val json = JSONObject(jsonStr)
                    val salt = HostServer.fromHex(json.optString("salt", ""))
                    val challenge = HostServer.fromHex(json.optString("challenge", ""))

                    val derivedKey = PinAuth.deriveKey(pin, salt)
                    val hmac = PinAuth.computeHmac(derivedKey, challenge)

                    val authRespObj = JSONObject()
                    authRespObj.put("hmac", HostServer.toHex(hmac))

                    val authRespPacket = Packet(
                        type = PacketType.AUTH_RESPONSE,
                        senderId = clientId,
                        payload = authRespObj.toString().toByteArray(Charsets.UTF_8)
                    )
                    authRespPacket.writeToStream(outputStream)
                }
                PacketType.JOIN_ACCEPT -> {
                    val jsonStr = String(packet.payload, Charsets.UTF_8)
                    val json = JSONObject(jsonStr)
                    val sessionKeyHex = json.optString("sessionKeyHex", "")
                    sessionKey = HostServer.fromHex(sessionKeyHex)

                    _connectionState.value = ConnectionState.Connected
                    isHandshakeFinished = true

                    // Start reading incoming packets loop
                    scope.launch {
                        readLoop()
                    }
                }
                PacketType.JOIN_REJECT -> {
                    val jsonStr = String(packet.payload, Charsets.UTF_8)
                    val json = JSONObject(jsonStr)
                    val reason = json.optString("reason", "Connection rejected")

                    _connectionState.value = ConnectionState.Rejected(reason)
                    isHandshakeFinished = true
                    disconnect()
                }
                else -> {
                    Log.w(TAG, "Unexpected packet during handshake: ${packet.type}")
                }
            }
        }
    }

    private suspend fun readLoop() {
        val currentSocket = socket ?: return
        val inputStream = currentSocket.inputStream
        try {
            while (_connectionState.value == ConnectionState.Connected) {
                val packet = Packet.readFromStream(inputStream)
                when (packet.type) {
                    PacketType.AUDIO -> {
                        _incomingAudioPackets.tryEmit(packet)
                    }
                    PacketType.MEMBER_LIST -> {
                        parseMemberList(packet.payload)
                    }
                    PacketType.LEAVE -> {
                        disconnect()
                    }
                    else -> {
                        Log.d(TAG, "Received packet: ${packet.type}")
                    }
                }
            }
        } catch (e: IOException) {
            Log.d(TAG, "Read loop disconnected: ${e.message}")
            if (_connectionState.value == ConnectionState.Connected) {
                _connectionState.value = ConnectionState.Disconnected
            }
        } finally {
            disconnect()
        }
    }

    private fun parseMemberList(payload: ByteArray) {
        try {
            val jsonStr = String(payload, Charsets.UTF_8)
            val jsonArray = JSONArray(jsonStr)
            val list = mutableListOf<Member>()
            for (i in 0 until jsonArray.length()) {
                val obj = jsonArray.getJSONObject(i)
                list.add(
                    Member(
                        id = obj.getString("id"),
                        alias = obj.getString("alias"),
                        bluetoothAddress = obj.optString("address", ""),
                        isHost = obj.optBoolean("isHost", false),
                        isMuted = obj.optBoolean("isMuted", false),
                        isSpeaking = obj.optBoolean("isSpeaking", false)
                    )
                )
            }
            _members.value = list
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing member list", e)
        }
    }

    fun sendAudioPacket(rawAudioFrame: ByteArray) {
        if (_connectionState.value != ConnectionState.Connected) return
        val key = sessionKey ?: return
        val encryptedPayload = SessionCrypto.encrypt(rawAudioFrame, key)

        val audioPacket = Packet(
            type = PacketType.AUDIO,
            senderId = clientId,
            sequenceNumber = sequenceNumber++,
            payload = encryptedPayload
        )

        sendPacket(audioPacket)
    }

    fun sendPacket(packet: Packet) {
        val currentSocket = socket ?: return
        scope.launch {
            try {
                packet.writeToStream(currentSocket.outputStream)
            } catch (e: Exception) {
                Log.e(TAG, "Error sending packet: ${packet.type}", e)
                disconnect()
            }
        }
    }

    fun leave() {
        val leavePacket = Packet(
            type = PacketType.LEAVE,
            senderId = clientId
        )
        sendPacket(leavePacket)
        disconnect()
    }

    fun disconnect() {
        _connectionState.value = ConnectionState.Disconnected
        try {
            socket?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Error closing client socket", e)
        }
        socket = null
        clientJob.cancel()
    }

    companion object {
        private const val TAG = "ClientConnection"
    }
}
