package com.example.drive_vc.model

enum class PacketType(val code: Byte) {
    JOIN_REQUEST(1),
    AUTH_CHALLENGE(2),
    AUTH_RESPONSE(3),
    JOIN_ACCEPT(4),
    JOIN_REJECT(5),
    AUDIO(6),
    MEMBER_LIST(7),
    LEAVE(8);

    companion object {
        fun fromCode(code: Byte): PacketType {
            return entries.firstOrNull { it.code == code }
                ?: throw IllegalArgumentException("Unknown PacketType code: $code")
        }
    }
}
