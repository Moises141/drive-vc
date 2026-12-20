package com.example.drive_vc.model

import java.util.UUID

data class Member(
    val id: String = UUID.randomUUID().toString(),
    val alias: String = AliasGenerator.generateAlias(),
    val bluetoothAddress: String = "",
    val isHost: Boolean = false,
    val isMuted: Boolean = false,
    val isSpeaking: Boolean = false,
    val joinedAt: Long = System.currentTimeMillis()
)
