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
        val baos = ByteArrayOutputStream()
        writeToStream(baos)
        return baos.toByteArray()
    }

    fun writeToStream(outputStream: OutputStream) {
        val dos = DataOutputStream(outputStream)
        dos.writeByte(MAGIC_0.toInt())
        dos.writeByte(MAGIC_1.toInt())
        dos.writeByte(type.code.toInt())
        
        val senderIdBytes = senderId.toByteArray(Charsets.UTF_8)
        dos.writeShort(senderIdBytes.size)
        dos.write(senderIdBytes)
        
        dos.writeLong(sequenceNumber)
        dos.writeInt(payload.size)
        dos.write(payload)
        dos.flush()
    }

    companion object {
        const val MAGIC_0: Byte = 0x44 // 'D'
        const val MAGIC_1: Byte = 0x56 // 'V'

        fun fromByteArray(bytes: ByteArray): Packet {
            val bais = ByteArrayInputStream(bytes)
            return readFromStream(bais)
        }

        fun readFromStream(inputStream: InputStream): Packet {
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
            val senderIdBytes = ByteArray(senderIdLen)
            dis.readFully(senderIdBytes)
            val senderId = String(senderIdBytes, Charsets.UTF_8)

            val sequenceNumber = dis.readLong()
            val payloadLen = dis.readInt()
            if (payloadLen < 0 || payloadLen > 10 * 1024 * 1024) { // 10MB safety sanity check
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
