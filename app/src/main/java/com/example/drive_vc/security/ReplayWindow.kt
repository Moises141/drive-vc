package com.example.drive_vc.security

import java.util.concurrent.ConcurrentHashMap

/**
 * Per-sender 64-frame sliding replay window.
 * Drops duplicate sequence numbers and frames older than 64 behind the highest seen.
 */
class ReplayWindow(private val windowSize: Int = 64) {

    private class SenderState {
        var initialized = false
        var maxSeq = 0L
        var bitmap = 0L
    }

    private val senders = ConcurrentHashMap<String, SenderState>()

    init {
        require(windowSize in 1..64) { "windowSize must be in 1..64" }
    }

    fun checkAndMark(senderId: String, sequenceNumber: Long): Boolean {
        if (sequenceNumber < 0L) return false
        val state = senders.computeIfAbsent(senderId) { SenderState() }
        synchronized(state) {
            if (!state.initialized) {
                state.initialized = true
                state.maxSeq = sequenceNumber
                state.bitmap = 1L
                return true
            }

            if (sequenceNumber > state.maxSeq) {
                val shift = sequenceNumber - state.maxSeq
                state.bitmap = if (shift >= windowSize) {
                    1L
                } else {
                    (state.bitmap shl shift.toInt()) or 1L
                }
                state.maxSeq = sequenceNumber
                return true
            }

            val diff = state.maxSeq - sequenceNumber
            if (diff >= windowSize) {
                return false
            }

            val mask = 1L shl diff.toInt()
            if ((state.bitmap and mask) != 0L) {
                return false
            }
            state.bitmap = state.bitmap or mask
            return true
        }
    }

    fun removeSender(senderId: String) {
        senders.remove(senderId)
    }

    fun clear() {
        senders.clear()
    }
}
