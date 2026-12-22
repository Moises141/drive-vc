package com.example.drive_vc

import android.bluetooth.le.ScanCallback
import com.example.drive_vc.ble.RoomAdvertiser
import com.example.drive_vc.ble.RoomScanner
import com.example.drive_vc.model.Member
import com.example.drive_vc.model.PacketType
import com.example.drive_vc.model.Room
import com.example.drive_vc.security.KeyExchange
import com.example.drive_vc.security.PinAuth
import com.example.drive_vc.security.ReplayWindow
import com.example.drive_vc.security.SessionCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.AEADBadTagException

class SecurityAndBleTest {

    @Test
    fun testEcdhKeyAgreementAndMutualProofs() {
        val hostKp = KeyExchange.generateKeyPair()
        val clientKp = KeyExchange.generateKeyPair()
        val hostPub = KeyExchange.encodePublicKey(hostKp.public)
        val clientPub = KeyExchange.encodePublicKey(clientKp.public)
        val salt = PinAuth.generateSalt()
        val challenge = PinAuth.generateChallenge()
        val hostSecret = KeyExchange.computeSharedSecret(hostKp, KeyExchange.decodePublicKey(clientPub))
        val clientSecret = KeyExchange.computeSharedSecret(clientKp, KeyExchange.decodePublicKey(hostPub))
        assertArrayEquals(hostSecret, clientSecret)
        val transcript = KeyExchange.buildTranscript(hostPub, clientPub, salt, challenge)
        val hostKeys = KeyExchange.deriveHandshakeKeys(hostSecret, transcript)
        val clientKeys = KeyExchange.deriveHandshakeKeys(clientSecret, transcript)
        assertArrayEquals(hostKeys.wrapKey, clientKeys.wrapKey)
        assertArrayEquals(hostKeys.authMacKey, clientKeys.authMacKey)
        val pinKey = PinAuth.deriveKey("5678", salt)
        val clientProof = KeyExchange.computeClientProof(clientKeys.authMacKey, pinKey, challenge)
        assertTrue(KeyExchange.constantTimeEquals(
            clientProof,
            KeyExchange.computeClientProof(hostKeys.authMacKey, pinKey, challenge)
        ))
        val hostProof = KeyExchange.computeHostProof(hostKeys.authMacKey, pinKey, challenge)
        assertTrue(KeyExchange.constantTimeEquals(
            hostProof,
            KeyExchange.computeHostProof(clientKeys.authMacKey, pinKey, challenge)
        ))
    }

    @Test(expected = AEADBadTagException::class)
    fun testGcmAadRejectsTamperedSequenceNumber() {
        val key = SessionCrypto.generateSessionKey()
        val aad = SessionCrypto.buildAad(PacketType.AUDIO, "member-1", 10L)
        val encrypted = SessionCrypto.encrypt(byteArrayOf(1, 2, 3, 4), key, aad)
        SessionCrypto.decrypt(encrypted, key, SessionCrypto.buildAad(PacketType.AUDIO, "member-1", 11L))
    }

    @Test
    fun testReplayWindowDropsDuplicatesAndOldFrames() {
        val window = ReplayWindow(windowSize = 64)
        assertTrue(window.checkAndMark("m1", 10L))
        assertFalse(window.checkAndMark("m1", 10L))
        assertTrue(window.checkAndMark("m1", 9L))
        assertFalse(window.checkAndMark("m1", 9L))
        assertTrue(window.checkAndMark("m1", 80L))
        assertFalse(window.checkAndMark("m1", 10L))
        assertTrue(window.checkAndMark("m1", 50L))
        assertTrue(window.checkAndMark("m2", 10L))
    }

    @Test
    fun testRoomAdvertiserV2WithClassicMacAndMaxMembers8() {
        val room = Room(
            id = "room_42",
            name = "CanyonRunners",
            hostId = "host_7",
            hostAlias = "Lead",
            isLocked = true,
            maxMembers = 8,
            members = listOf(
                Member(id = "1", alias = "A", isHost = true),
                Member(id = "2", alias = "B"),
                Member(id = "3", alias = "C")
            )
        )
        val mac = "AA:BB:CC:DD:EE:11"
        val encoded = RoomAdvertiser.encodeRoomData(room, classicMac = mac)
        assertTrue("Manufacturer data payload must fit within 27 bytes", encoded.size <= RoomAdvertiser.MAX_MFG_PAYLOAD_BYTES)
        val decoded = RoomAdvertiser.decodeRoomData(encoded, deviceAddress = "02:11:22:33:44:55")
        assertNotNull(decoded)
        assertTrue(decoded!!.isLocked)
        assertEquals(8, decoded.maxMembers)
        assertEquals(3, decoded.members.size)
        assertEquals(mac, decoded.hostBluetoothAddress)
    }

    @Test
    fun testUtf8SafeTruncationDoesNotSplitMultiByteChars() {
        val truncated = RoomAdvertiser.truncateUtf8Safe("A🚗B🚗C", 6)
        val roundTripped = String(truncated, Charsets.UTF_8)
        assertFalse(roundTripped.contains('\uFFFD'))
        assertTrue(truncated.size <= 6)
    }

    @Test
    fun testRoomScannerPrunesStaleRooms() {
        val scanner = RoomScanner(bluetoothAdapter = null, staleTimeoutMs = 5_000L)
        val room = Room(id = "room_1", name = "Old", hostId = "h1", hostAlias = "Lead")
        scanner.recordRoom(room, deviceAddress = "AA:BB:CC:DD:EE:FF", rssi = -55, nowMs = 1_000L)
        assertEquals(1, scanner.discoveredRooms.value.size)
        scanner.pruneStaleRooms(nowMs = 4_000L)
        assertEquals(1, scanner.discoveredRooms.value.size)
        scanner.pruneStaleRooms(nowMs = 6_500L)
        assertTrue(scanner.discoveredRooms.value.isEmpty())
    }

    @Test
    fun testRoomScannerErrorMessagesAreReadable() {
        assertEquals(
            "A BLE scan is already running",
            RoomScanner.getErrorMessage(ScanCallback.SCAN_FAILED_ALREADY_STARTED)
        )
        assertEquals(
            "The app could not register for BLE scanning",
            RoomScanner.getErrorMessage(ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED)
        )
        assertEquals(
            "Internal Bluetooth system error while scanning",
            RoomScanner.getErrorMessage(ScanCallback.SCAN_FAILED_INTERNAL_ERROR)
        )
        assertTrue(
            RoomScanner.getErrorMessage(ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED)
                .contains("BLE scanning is unavailable")
        )
        assertEquals(
            "The device is out of BLE scan resources",
            RoomScanner.getErrorMessage(ScanCallback.SCAN_FAILED_OUT_OF_HARDWARE_RESOURCES)
        )
        assertTrue(RoomScanner.getErrorMessage(6).contains("too frequently"))
        assertEquals("Unknown BLE scan error (code 99)", RoomScanner.getErrorMessage(99))
    }

    @Test
    fun testRoomScannerStartScanWithoutAdapterReportsFeatureUnsupported() {
        val scanner = RoomScanner(bluetoothAdapter = null)
        var errorCode: Int? = null
        scanner.startScan(onScanFailed = { errorCode = it })
        assertEquals(ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED, errorCode)
        assertFalse(scanner.isScanning)
    }
}
