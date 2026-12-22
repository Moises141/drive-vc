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

    @Test
    fun testPostAuthPayloadCapEnforcedAt64Kb() {
        assertEquals(64 * 1024, Packet.MAX_PAYLOAD_BYTES)

        val maxAllowed = Packet(
            type = PacketType.AUDIO,
            senderId = "member-ok",
            sequenceNumber = 7L,
            payload = ByteArray(Packet.MAX_PAYLOAD_BYTES) { (it % 127).toByte() }
        )
        val parsed = Packet.fromByteArray(maxAllowed.toByteArray())
        assertEquals(Packet.MAX_PAYLOAD_BYTES, parsed.payload.size)

        val oversized = Packet(
            type = PacketType.AUDIO,
            senderId = "member-too-big",
            sequenceNumber = 8L,
            payload = ByteArray(Packet.MAX_PAYLOAD_BYTES + 1)
        )
        val bytes = oversized.toByteArray()
        var threw = false
        try {
            Packet.fromByteArray(bytes)
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertEquals("Expected IllegalArgumentException for oversized payload", true, threw)
    }

    @Test
    fun testSenderIdCapEnforced() {
        val oversizedId = "x".repeat(Packet.MAX_SENDER_ID_BYTES + 1)
        var writeThrew = false
        try {
            Packet(PacketType.AUDIO, oversizedId, payload = byteArrayOf(1)).toByteArray()
        } catch (_: IllegalArgumentException) {
            writeThrew = true
        }
        assertEquals(true, writeThrew)

        val valid = Packet(PacketType.AUDIO, "member-ok", payload = byteArrayOf(1, 2, 3)).toByteArray()
        val parsed = Packet.fromByteArray(valid)
        assertEquals("member-ok", parsed.senderId)
    }
}
