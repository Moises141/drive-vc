package com.example.drive_vc.manager

import android.view.KeyEvent

object PttKeyHandler {

    fun isPttKeyEvent(keyCode: Int): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_HEADSETHOOK,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MUTE,
            KeyEvent.KEYCODE_VOLUME_MUTE,
            KeyEvent.KEYCODE_MEDIA_RECORD,
            KeyEvent.KEYCODE_STEM_PRIMARY,
            KeyEvent.KEYCODE_STEM_1,
            KeyEvent.KEYCODE_STEM_2 -> true
            else -> false
        }
    }

    fun handleKeyEvent(event: KeyEvent, manager: VoiceRoomManager): Boolean {
        if (!isPttKeyEvent(event.keyCode)) return false

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) {
                    if (event.keyCode == KeyEvent.KEYCODE_MUTE ||
                        event.keyCode == KeyEvent.KEYCODE_VOLUME_MUTE
                    ) {
                        manager.toggleMute()
                    } else {
                        manager.setPttPressed(true)
                    }
                }
                return true
            }
            KeyEvent.ACTION_UP -> {
                if (event.keyCode != KeyEvent.KEYCODE_MUTE &&
                    event.keyCode != KeyEvent.KEYCODE_VOLUME_MUTE
                ) {
                    manager.setPttPressed(false)
                }
                return true
            }
        }
        return false
    }
}
