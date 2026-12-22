package com.example.drive_vc

import com.example.drive_vc.ble.DiscoveredRoom
import com.example.drive_vc.ble.RoomScanner
import com.example.drive_vc.manager.PttState
import com.example.drive_vc.manager.RoomRole
import com.example.drive_vc.manager.RoomSessionStatus
import com.example.drive_vc.manager.VoiceRoomManager
import com.example.drive_vc.model.Room
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceRoomManagerTest {

    private lateinit var manager: VoiceRoomManager
    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        manager = VoiceRoomManager(context = null)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun testInitialUiState() {
        val state = manager.uiState.value
        assertEquals(RoomSessionStatus.IDLE, state.status)
        assertEquals(RoomRole.NONE, state.role)
        assertNull(state.currentRoom)
        assertTrue(state.userAlias.isNotEmpty())
        assertFalse(state.isMuted)
        assertFalse(state.isPttPressed)
        assertEquals(PttState.LISTENING, state.pttState)
        assertTrue(state.members.isEmpty())
        assertNull(state.pinPrompt)
    }

    @Test
    fun testSetCustomUserAlias() {
        manager.setCustomUserAlias("Apex Driver 99")
        assertEquals("Apex Driver 99", manager.uiState.value.userAlias)
    }

    @Test
    fun testPttAndMuteStateTransitions() {
        // Initially Listening
        assertEquals(PttState.LISTENING, manager.uiState.value.pttState)

        // Press PTT
        manager.setPttPressed(true)
        assertTrue(manager.uiState.value.isPttPressed)
        assertEquals(PttState.TALKING, manager.uiState.value.pttState)

        // Release PTT
        manager.setPttPressed(false)
        assertFalse(manager.uiState.value.isPttPressed)
        assertEquals(PttState.LISTENING, manager.uiState.value.pttState)

        // Mute while listening
        manager.setMuted(true)
        assertTrue(manager.uiState.value.isMuted)
        assertEquals(PttState.MUTED, manager.uiState.value.pttState)

        // Press PTT while Muted -> Should stay MUTED
        manager.setPttPressed(true)
        assertTrue(manager.uiState.value.isPttPressed)
        assertEquals(PttState.MUTED, manager.uiState.value.pttState)

        // Unmute -> Should become TALKING because PTT is pressed
        manager.setMuted(false)
        assertFalse(manager.uiState.value.isMuted)
        assertEquals(PttState.TALKING, manager.uiState.value.pttState)

        // Release PTT
        manager.setPttPressed(false)
        assertEquals(PttState.LISTENING, manager.uiState.value.pttState)
    }

    @Test
    fun testPinAuthPromptHandling() {
        val dummyRoom = Room(name = "Secret Convoy", hostId = "host123", hostAlias = "Host", isLocked = true)
        val discovered = DiscoveredRoom(room = dummyRoom, deviceAddress = "00:11:22:33:44:55", rssi = -50)

        // Attempt joining locked room with empty PIN -> triggers pin prompt
        manager.joinRoom(discoveredRoom = discovered, pin = "")
        val state = manager.uiState.value

        assertNotNull(state.pinPrompt)
        assertEquals("Secret Convoy", state.pinPrompt?.discoveredRoom?.room?.name)

        // Cancel PIN prompt
        manager.cancelPinPrompt()
        assertNull(manager.uiState.value.pinPrompt)
    }

    @Test
    fun testHostAndLeaveRoomTransitions() {
        manager.setCustomUserAlias("Convoy Leader")
        manager.hostRoom(roomName = "Night Cruisers", pin = "1234", maxMembers = 4)

        val hostingState = manager.uiState.value
        assertEquals(RoomSessionStatus.HOSTING, hostingState.status)
        assertEquals(RoomRole.HOST, hostingState.role)
        assertNotNull(hostingState.currentRoom)
        assertEquals("Night Cruisers", hostingState.currentRoom?.name)
        assertTrue(hostingState.currentRoom?.isLocked == true)
        assertEquals("Convoy Leader", hostingState.userAlias)
        assertEquals(1, hostingState.members.size)
        assertEquals("Convoy Leader", hostingState.members.first().alias)

        // Leave room
        manager.leaveRoom()

        val idleState = manager.uiState.value
        assertEquals(RoomSessionStatus.IDLE, idleState.status)
        assertEquals(RoomRole.NONE, idleState.role)
        assertNull(idleState.currentRoom)
        assertTrue(idleState.members.isEmpty())
        assertFalse(idleState.isMuted)
        assertFalse(idleState.isPttPressed)
        assertEquals(PttState.LISTENING, idleState.pttState)
    }

    @Test
    fun testToggleMuteAndPtt() {
        assertFalse(manager.uiState.value.isMuted)
        manager.toggleMute()
        assertTrue(manager.uiState.value.isMuted)
        assertEquals(PttState.MUTED, manager.uiState.value.pttState)

        manager.toggleMute()
        assertFalse(manager.uiState.value.isMuted)
        assertEquals(PttState.LISTENING, manager.uiState.value.pttState)

        assertFalse(manager.uiState.value.isPttPressed)
        manager.togglePtt()
        assertTrue(manager.uiState.value.isPttPressed)
        assertEquals(PttState.TALKING, manager.uiState.value.pttState)

        manager.togglePtt()
        assertFalse(manager.uiState.value.isPttPressed)
        assertEquals(PttState.LISTENING, manager.uiState.value.pttState)
    }

    @Test
    fun testOpenMicAndDeafenState() {
        manager.setOpenMic(true)
        assertTrue(manager.uiState.value.isOpenMic)
        assertEquals(PttState.TALKING, manager.uiState.value.pttState)
        assertFalse(manager.uiState.value.isPttPressed)

        manager.setMuted(true)
        assertEquals(PttState.MUTED, manager.uiState.value.pttState)

        manager.setMuted(false)
        assertEquals(PttState.TALKING, manager.uiState.value.pttState)

        manager.setOpenMic(false)
        assertFalse(manager.uiState.value.isOpenMic)
        assertEquals(PttState.LISTENING, manager.uiState.value.pttState)

        manager.setDeafened(true)
        assertTrue(manager.uiState.value.isDeafened)
        manager.setDeafened(false)
        assertFalse(manager.uiState.value.isDeafened)
    }

    @Test
    fun testResetError() {
        manager.joinRoom(
            DiscoveredRoom(
                room = Room(name = "Test", hostId = "1", hostAlias = "Host1"),
                deviceAddress = "00:00:00:00:00:00",
                rssi = -60
            )
        )
        // Error state set because Bluetooth device address is mock or adapter returns null
        assertEquals(RoomSessionStatus.ERROR, manager.uiState.value.status)
        assertNotNull(manager.uiState.value.errorMessage)

        manager.resetError()
        assertNull(manager.uiState.value.errorMessage)
    }

    @Test
    fun testJoinExpiredRoomFailsCleanly() {
        val scanner = RoomScanner(bluetoothAdapter = null, staleTimeoutMs = 1_000L)
        val room = Room(id = "room_ghost", name = "Closed Convoy", hostId = "h1", hostAlias = "Lead")
        val recorded = scanner.recordRoom(
            room = room,
            deviceAddress = "AA:BB:CC:DD:EE:FF",
            rssi = -60,
            nowMs = System.currentTimeMillis() - 5_000L
        )
        manager = VoiceRoomManager(context = null, roomScanner = scanner, bluetoothAdapter = null)

        manager.joinRoom(recorded)

        val state = manager.uiState.value
        assertEquals(RoomSessionStatus.ERROR, state.status)
        assertNotNull(state.errorMessage)
        assertTrue(state.errorMessage!!.contains("no longer available"))
        assertNull(state.currentRoom)
        scanner.stopExpirationTicker()
    }

    @Test
    fun testStartScanningWithoutBluetoothAdapterShowsClearError() {
        manager = VoiceRoomManager(context = null, bluetoothAdapter = null)
        manager.startScanning()

        val state = manager.uiState.value
        assertFalse(state.isScanning)
        assertFalse(state.requestEnableBluetooth)
        assertNotNull(state.errorMessage)
        assertTrue(state.errorMessage!!.contains("Bluetooth is not available"))
    }
}
