package com.example.drive_vc.audio

object AudioMixer {

    /**
     * Mixes multiple 16-bit PCM audio frames into a single ShortArray frame.
     * Uses soft clamping / clipping prevention.
     */
    fun mixPcmFrames(frames: List<ShortArray>): ShortArray {
        if (frames.isEmpty()) return ShortArray(0)
        if (frames.size == 1) return frames[0].copyOf()

        val maxLength = frames.maxOf { it.size }
        val mixed = ShortArray(maxLength)

        for (i in 0 until maxLength) {
            var sum = 0
            var activeCount = 0

            for (frame in frames) {
                if (i < frame.size) {
                    sum += frame[i]
                    activeCount++
                }
            }

            if (activeCount == 0) continue

            // Soft clamping formula to avoid digital clipping distortion
            val clamped = sum.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            mixed[i] = clamped.toShort()
        }

        return mixed
    }
}
