package com.example.drive_vc

import com.example.drive_vc.model.Packet
import com.example.drive_vc.model.PacketType
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class PacketTest {

    @Test
    fun testPacketSerializationAllTypes() {
        val types = PacketType.entries.toTypedArray()
        for (type in types) {
            val payload = "Test payload for $type".toByteArray(Charsets.UTF_8)
            val packet = Packet(
                type = type,
                senderId = "sender-uuid-1234",
                sequenceNumber = 42L,
                payload = payload
            )

            val bytes = packet.toByteArray()
            val deserialized = Packet.fromByteArray(bytes)

            assertEquals(packet.type, deserialized.type)
            assertEquals(packet.senderId, deserialized.senderId)
            assertEquals(packet.sequenceNumber, deserialized.sequenceNumber)
            assertArrayEquals(packet.payload, deserialized.payload)
            assertEquals(packet, deserialized)
        }
    }

    @Test
    fun testPacketStreamIOWithMagicBytes() {
        val packet = Packet(
            type = PacketType.AUDIO,
            senderId = "member-55",
            sequenceNumber = 1001L,
            payload = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05)
        )

        val baos = ByteArrayOutputStream()
        // Write garbage noise before packet to test magic byte sync
        baos.write(byteArrayOf(0x00, 0x11, 0x22, 0x33))
        packet.writeToStream(baos)

        val inputStream = ByteArrayInputStream(baos.toByteArray())
        val readPacket = Packet.readFromStream(inputStream)

        assertEquals(packet.type, readPacket.type)
        assertEquals(packet.senderId, readPacket.senderId)
        assertEquals(packet.sequenceNumber, readPacket.sequenceNumber)
        assertArrayEquals(packet.payload, readPacket.payload)
    }
}
