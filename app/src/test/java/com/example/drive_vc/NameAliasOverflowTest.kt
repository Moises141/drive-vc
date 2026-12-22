package com.example.drive_vc

import com.example.drive_vc.ble.RoomAdvertiser
import com.example.drive_vc.model.Member
import com.example.drive_vc.model.Packet
import com.example.drive_vc.model.PacketType
import com.example.drive_vc.model.Room
import com.example.drive_vc.transport.ControlJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NameAliasOverflowTest {

    @Test
    fun increasingRoomNamesStayInsideAdvertisementBudgetAndTruncateSafely() {
        val cases = listOf(
            AdvertCase(classicMac = null, l2capPsm = 0, expectedNameBytes = 15),
            AdvertCase(classicMac = null, l2capPsm = 141, expectedNameBytes = 13),
            AdvertCase(classicMac = "AA:BB:CC:DD:EE:11", l2capPsm = 0, expectedNameBytes = 9),
            AdvertCase(classicMac = "AA:BB:CC:DD:EE:11", l2capPsm = 141, expectedNameBytes = 7)
        )

        for (case in cases) {
            var firstTruncatedLength: Int? = null
            for (length in 0..40) {
                val name = "N".repeat(length)
                val room = Room(
                    id = "room_overflow",
                    name = name,
                    hostId = "host_overflow",
                    hostAlias = "Lead",
                    l2capPsm = case.l2capPsm,
                    members = listOf(Member(id = "1", alias = "A", isHost = true))
                )
                val encoded = RoomAdvertiser.encodeRoomData(room, classicMac = case.classicMac)
                assertTrue(
                    "Advert payload overflowed 27-byte budget at name length $length: ${encoded.size}",
                    encoded.size <= RoomAdvertiser.MAX_MFG_PAYLOAD_BYTES
                )

                val decoded = RoomAdvertiser.decodeRoomData(encoded, deviceAddress = "7A:11:22:33:44:55")
                assertNotNull(decoded)
                val decodedName = decoded!!.name
                assertFalse(decodedName.contains('\uFFFD'))
                assertTrue(decodedName.length <= name.length)
                assertTrue(name.startsWith(decodedName))
                assertTrue(decodedName.toByteArray(Charsets.UTF_8).size <= case.expectedNameBytes)

                if (length <= case.expectedNameBytes) {
                    assertEquals(
                        "Name of length $length should round-trip for budget ${case.expectedNameBytes}",
                        name,
                        decodedName
                    )
                } else {
                    if (firstTruncatedLength == null) firstTruncatedLength = length
                    assertEquals(case.expectedNameBytes, decodedName.length)
                    assertEquals("N".repeat(case.expectedNameBytes), decodedName)
                }
            }
            assertEquals(
                "First truncated ASCII name length should be budget+1",
                case.expectedNameBytes + 1,
                firstTruncatedLength
            )
        }
    }

    @Test
    fun increasingUtf8RoomNamesTruncateOnCharacterBoundaries() {
        val roomBase = Room(
            id = "room_utf8",
            name = "",
            hostId = "host_utf8",
            hostAlias = "Lead",
            members = listOf(Member(id = "1", alias = "A", isHost = true))
        )
        var firstTruncatedChars: Int? = null
        for (chars in 0..20) {
            val name = "🚗".repeat(chars)
            val encoded = RoomAdvertiser.encodeRoomData(roomBase.copy(name = name))
            assertTrue(encoded.size <= RoomAdvertiser.MAX_MFG_PAYLOAD_BYTES)
            val decoded = RoomAdvertiser.decodeRoomData(encoded)
            assertNotNull(decoded)
            val decodedName = decoded!!.name
            assertFalse(decodedName.contains('\uFFFD'))
            assertTrue(name.startsWith(decodedName))
            assertEquals(0, decodedName.length % 2)
            if (decodedName != name && firstTruncatedChars == null) {
                firstTruncatedChars = chars
            }
        }
        // Unadorned v3 payload leaves 15 name bytes; each car emoji is 4 UTF-8 bytes, so 3 fit.
        assertEquals(4, firstTruncatedChars)
        val fitting = RoomAdvertiser.decodeRoomData(
            RoomAdvertiser.encodeRoomData(roomBase.copy(name = "🚗".repeat(3)))
        )
        assertEquals("🚗".repeat(3), fitting!!.name)
        val overflowed = RoomAdvertiser.decodeRoomData(
            RoomAdvertiser.encodeRoomData(roomBase.copy(name = "🚗".repeat(4)))
        )
        assertEquals("🚗".repeat(3), overflowed!!.name)
    }

    @Test
    fun increasingAliasesRoundTripThroughMemberListUntilPacketSenderLimit() {
        var lastAcceptedAliasBytes = 0
        for (length in 1..80) {
            val alias = "A".repeat(length)
            val encoded = ControlJson.encodeMemberList(
                listOf(Member(id = "member-$length", alias = alias, isHost = false))
            )
            val parsed = ControlJson.parseMemberList(encoded)
            assertEquals(1, parsed.size)
            assertEquals(alias, parsed.single().alias)
            lastAcceptedAliasBytes = length

            val senderId = "id".padEnd(length.coerceAtMost(Packet.MAX_SENDER_ID_BYTES), 'x')
                .take(length.coerceAtMost(Packet.MAX_SENDER_ID_BYTES + 8))
            if (senderId.toByteArray(Charsets.UTF_8).size <= Packet.MAX_SENDER_ID_BYTES) {
                val packet = Packet(PacketType.MEMBER_LIST, senderId, payload = encoded.toByteArray())
                val restored = Packet.fromByteArray(packet.toByteArray())
                assertEquals(senderId, restored.senderId)
            }
        }
        assertEquals(80, lastAcceptedAliasBytes)

        val oversizedSender = "S".repeat(Packet.MAX_SENDER_ID_BYTES + 1)
        var rejected = false
        try {
            Packet(PacketType.JOIN_REQUEST, oversizedSender, payload = "alias".toByteArray()).toByteArray()
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue("Sender IDs longer than ${Packet.MAX_SENDER_ID_BYTES} bytes must be rejected", rejected)

        val maxSender = "S".repeat(Packet.MAX_SENDER_ID_BYTES)
        val accepted = Packet.fromByteArray(
            Packet(PacketType.JOIN_REQUEST, maxSender, payload = "A".repeat(32).toByteArray()).toByteArray()
        )
        assertEquals(maxSender, accepted.senderId)
    }

    private data class AdvertCase(
        val classicMac: String?,
        val l2capPsm: Int,
        val expectedNameBytes: Int
    )
}
