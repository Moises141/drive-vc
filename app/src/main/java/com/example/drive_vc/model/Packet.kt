package com.example.drive_vc.model

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream

data class Packet(
    val type: PacketType,
    val senderId: String,
    val sequenceNumber: Long = 0L,
    val payload: ByteArray = ByteArray(0)
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as Packet

        if (type != other.type) return false
        if (senderId != other.senderId) return false
        if (sequenceNumber != other.sequenceNumber) return false
        if (!payload.contentEquals(other.payload)) return false

        return true
    }

    override fun hashCode(): Int {
        var result = type.hashCode()
        result = 31 * result + senderId.hashCode()
        result = 31 * result + sequenceNumber.hashCode()
        result = 31 * result + payload.contentHashCode()
        return result
    }

    fun toByteArray(): ByteArray {
        val senderIdBytes = senderId.toByteArray(Charsets.UTF_8)
        require(senderIdBytes.size <= MAX_SENDER_ID_BYTES) {
            "Sender ID exceeds $MAX_SENDER_ID_BYTES bytes"
        }
        val baos = ByteArrayOutputStream(17 + senderIdBytes.size + payload.size)
        val dos = DataOutputStream(baos)
        dos.writeByte(MAGIC_0.toInt())
        dos.writeByte(MAGIC_1.toInt())
        dos.writeByte(type.code.toInt())
        dos.writeShort(senderIdBytes.size)
        dos.write(senderIdBytes)
        dos.writeLong(sequenceNumber)
        dos.writeInt(payload.size)
        dos.write(payload)
        dos.flush()
        return baos.toByteArray()
    }

    /**
     * Serializes the entire packet to a single buffer before writing so a single
     * write call hits the underlying stream instead of multiple small header writes.
     */
    fun writeToStream(outputStream: OutputStream) {
        val frame = toByteArray()
        outputStream.write(frame)
        outputStream.flush()
    }

    companion object {
        const val MAGIC_0: Byte = 0x44 // 'D'
        const val MAGIC_1: Byte = 0x56 // 'V'
        const val MAX_HANDSHAKE_PAYLOAD_BYTES: Int = 16 * 1024 // 16 KB pre-auth cap
        const val MAX_PAYLOAD_BYTES: Int = 64 * 1024 // 64 KB post-auth cap
        const val MAX_SENDER_ID_BYTES: Int = 64

        fun fromByteArray(bytes: ByteArray, maxPayloadBytes: Int = MAX_PAYLOAD_BYTES): Packet {
            val bais = ByteArrayInputStream(bytes)
            return readFromStream(bais, maxPayloadBytes)
        }

        fun readFromStream(
            inputStream: InputStream,
            maxPayloadBytes: Int = MAX_PAYLOAD_BYTES
        ): Packet {
            val dis = DataInputStream(inputStream)

            // Sync to magic bytes
            var b0 = dis.readByte()
            var b1 = dis.readByte()
            while (!(b0 == MAGIC_0 && b1 == MAGIC_1)) {
                b0 = b1
                b1 = dis.readByte()
            }

            val typeCode = dis.readByte()
            val type = PacketType.fromCode(typeCode)

            val senderIdLen = dis.readUnsignedShort()
            if (senderIdLen > MAX_SENDER_ID_BYTES) {
                throw IllegalArgumentException("Invalid sender ID length: $senderIdLen")
            }
            val senderIdBytes = ByteArray(senderIdLen)
            dis.readFully(senderIdBytes)
            val senderId = String(senderIdBytes, Charsets.UTF_8)

            val sequenceNumber = dis.readLong()
            val payloadLen = dis.readInt()
            if (payloadLen < 0 || payloadLen > maxPayloadBytes) {
                throw IllegalArgumentException("Invalid payload length: $payloadLen")
            }
            val payload = ByteArray(payloadLen)
            dis.readFully(payload)

            return Packet(
                type = type,
                senderId = senderId,
                sequenceNumber = sequenceNumber,
                payload = payload
            )
        }
    }
}
