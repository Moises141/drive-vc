package com.example.drive_vc

import android.view.KeyEvent
import com.example.drive_vc.manager.PttKeyHandler
import com.example.drive_vc.manager.PttState
import com.example.drive_vc.manager.VoiceRoomUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PttKeyHandlerTest {

    @Test
    fun testIsPttKeyEvent() {
        assertTrue(PttKeyHandler.isPttKeyEvent(KeyEvent.KEYCODE_HEADSETHOOK))
        assertTrue(PttKeyHandler.isPttKeyEvent(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        assertTrue(PttKeyHandler.isPttKeyEvent(KeyEvent.KEYCODE_MUTE))
        assertTrue(PttKeyHandler.isPttKeyEvent(KeyEvent.KEYCODE_VOLUME_MUTE))
        assertTrue(PttKeyHandler.isPttKeyEvent(KeyEvent.KEYCODE_STEM_PRIMARY))

        assertFalse(PttKeyHandler.isPttKeyEvent(KeyEvent.KEYCODE_A))
        assertFalse(PttKeyHandler.isPttKeyEvent(KeyEvent.KEYCODE_ENTER))
        assertFalse(PttKeyHandler.isPttKeyEvent(KeyEvent.KEYCODE_HOME))
    }

    @Test
    fun testVoiceRoomUiStatePttLogic() {
        val defaultState = VoiceRoomUiState()
        assertEquals(PttState.LISTENING, defaultState.pttState)
        assertFalse(defaultState.isMuted)
        assertFalse(defaultState.isPttPressed)

        val pttPressedState = defaultState.copy(
            isPttPressed = true,
            pttState = PttState.TALKING
        )
        assertEquals(PttState.TALKING, pttPressedState.pttState)

        val mutedState = pttPressedState.copy(
            isMuted = true,
            pttState = PttState.MUTED
        )
        assertEquals(PttState.MUTED, mutedState.pttState)
    }
}
