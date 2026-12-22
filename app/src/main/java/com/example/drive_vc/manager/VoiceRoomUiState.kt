package com.example.drive_vc.manager

import com.example.drive_vc.ble.DiscoveredRoom
import com.example.drive_vc.model.Member
import com.example.drive_vc.model.Room

enum class RoomRole {
    NONE,
    HOST,
    CLIENT
}

enum class RoomSessionStatus {
    IDLE,
    SCANNING,
    HOSTING,
    CONNECTING,
    AUTHENTICATING,
    CONNECTED,
    DISCONNECTED,
    ERROR
}

enum class PttState {
    LISTENING,
    TALKING,
    MUTED
}

data class PinAuthPrompt(
    val discoveredRoom: DiscoveredRoom,
    val attemptsLeft: Int? = null,
    val errorMessage: String? = null
)

data class VoiceRoomUiState(
    val status: RoomSessionStatus = RoomSessionStatus.IDLE,
    val role: RoomRole = RoomRole.NONE,
    val currentRoom: Room? = null,
    val userAlias: String = "",
    val userId: String = "",
    val isMuted: Boolean = false,
    val isPttPressed: Boolean = false,
    val isOpenMic: Boolean = false,
    val isDeafened: Boolean = false,
    val pttState: PttState = PttState.LISTENING,
    val members: List<Member> = emptyList(),
    val discoveredRooms: List<DiscoveredRoom> = emptyList(),
    val isScanning: Boolean = false,
    val backgroundScanEnabled: Boolean = false,
    val pinPrompt: PinAuthPrompt? = null,
    val errorMessage: String? = null,
    val requestEnableBluetooth: Boolean = false
)
