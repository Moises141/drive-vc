package com.example.drive_vc

import com.example.drive_vc.audio.AudioMixer
import com.example.drive_vc.audio.OpusAudioCodec
import com.example.drive_vc.audio.PcmAudioCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioCodecAndMixerTest {

    @Test
    fun testPcmAudioCodecSymmetry() {
        val codec = PcmAudioCodec()
        val originalPcm = ShortArray(320) { (it * 10).toShort() }

        val encoded = codec.encode(originalPcm)
        assertEquals(640, encoded.size) // 320 samples * 2 bytes/sample

        val decoded = codec.decode(encoded)
        assertArrayEquals(originalPcm, decoded)
    }

    @Test
    fun testOpusAudioCodecCompressionAndSymmetry() {
        val codec = OpusAudioCodec()
        val originalPcm = ShortArray(320) { (it * 20).toShort() }

        val encoded = codec.encode(originalPcm)
        // 320 samples -> compressed ~164 bytes (4x compression ratio)
        assertTrue("Encoded size should be significantly smaller than raw PCM", encoded.size < 320 * 2)

        val decoded = codec.decode(encoded)
        assertEquals(originalPcm.size, decoded.size)
    }

    @Test
    fun testAudioMixerSingleAndMultipleFrames() {
        val frame1 = ShortArray(10) { 1000 }
        val frame2 = ShortArray(10) { 2000 }

        // Test single frame mixing
        val singleMixed = AudioMixer.mixPcmFrames(listOf(frame1))
        assertArrayEquals(frame1, singleMixed)

        // Test two frames mixing
        val doubleMixed = AudioMixer.mixPcmFrames(listOf(frame1, frame2))
        for (i in 0 until 10) {
            assertEquals(3000.toShort(), doubleMixed[i])
        }

        // Test clipping / soft clamping
        val highFrame1 = ShortArray(10) { 25000 }
        val highFrame2 = ShortArray(10) { 20000 }
        val clampedMixed = AudioMixer.mixPcmFrames(listOf(highFrame1, highFrame2))
        for (i in 0 until 10) {
            assertEquals(Short.MAX_VALUE, clampedMixed[i])
        }
    }
}
