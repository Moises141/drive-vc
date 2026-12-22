package com.example.drive_vc.model

import java.util.UUID

data class Room(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val hostId: String,
    val hostAlias: String,
    val hostBluetoothAddress: String = "",
    val l2capPsm: Int = 0,
    val isLocked: Boolean = false,
    val maxMembers: Int = 8,
    val members: List<Member> = emptyList(),
    val createdAt: Long = System.currentTimeMillis()
)
