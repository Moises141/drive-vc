package com.example.drive_vc

import com.example.drive_vc.ble.RoomAdvertiser
import com.example.drive_vc.model.Member
import com.example.drive_vc.model.Room
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomAndMemberTest {

    @Test
    fun testMemberModelCreation() {
        val member = Member(
            alias = "Shadow Hawk 07",
            bluetoothAddress = "00:11:22:33:44:55",
            isHost = true
        )

        assertNotNull(member.id)
        assertEquals("Shadow Hawk 07", member.alias)
        assertEquals("00:11:22:33:44:55", member.bluetoothAddress)
        assertTrue(member.isHost)
        assertFalse(member.isMuted)
        assertFalse(member.isSpeaking)
    }

    @Test
    fun testRoomModelCreationAndAdvertisementEncoding() {
        val hostMember = Member(alias = "Host", isHost = true)
        val room = Room(
            name = "Highway Convoy",
            hostId = hostMember.id,
            hostAlias = hostMember.alias,
            isLocked = true,
            maxMembers = 6,
            members = listOf(hostMember)
        )

        assertEquals("Highway Convoy", room.name)
        assertTrue(room.isLocked)
        assertEquals(6, room.maxMembers)
        assertEquals(1, room.members.size)

        // Test room advertisement payload encoding & decoding
        val encodedBytes = RoomAdvertiser.encodeRoomData(room)
        assertNotNull(encodedBytes)
        assertTrue(encodedBytes.size >= 10)

        val decodedRoom = RoomAdvertiser.decodeRoomData(
            data = encodedBytes,
            deviceAddress = "AA:BB:CC:DD:EE:FF",
            rssi = -65
        )

        assertNotNull(decodedRoom)
        // v3 Manufacturer Data without Classic MAC leaves hostBluetoothAddress empty.
        // The scanner keeps the BLE scan address separately for L2CAP joins.
        assertEquals("Highway Convoy", decodedRoom!!.name)
        assertTrue(decodedRoom.isLocked)
        assertEquals("", decodedRoom.hostBluetoothAddress)
        assertEquals(0, decodedRoom.l2capPsm)
    }
}
