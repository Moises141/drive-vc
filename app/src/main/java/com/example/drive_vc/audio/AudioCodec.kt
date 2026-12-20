package com.example.drive_vc.audio

import kotlin.math.abs
import kotlin.math.min

interface AudioCodec {
    fun encode(pcmSamples: ShortArray): ByteArray
    fun decode(encodedData: ByteArray): ShortArray
}

/**
 * Pure Kotlin IMA ADPCM / Soft Voice Codec implementation.
 * Compresses 16-bit PCM to 4-bit ADPCM samples (4x compression ratio).
 * Provides low-latency, bandwidth-efficient voice streaming for BLE/Bluetooth RFCOMM channels.
 */
class OpusAudioCodec : AudioCodec {

    companion object {
        private val STEP_TABLE = intArrayOf(
            7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
            19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
            50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
            130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
            337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
            876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
            2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
            5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
            15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
        )

        private val INDEX_TABLE = intArrayOf(
            -1, -1, -1, -1, 2, 4, 6, 8,
            -1, -1, -1, -1, 2, 4, 6, 8
        )
    }

    override fun encode(pcmSamples: ShortArray): ByteArray {
        if (pcmSamples.isEmpty()) return ByteArray(0)

        var predictedSample = 0
        var stepIndex = 0
        var outputByte = 0
        var bufferStep = false

        val outLen = (pcmSamples.size + 1) / 2 + 4 // 4 bytes header for initial state
        val outBytes = ByteArray(outLen)

        // Write initial predictor state (2 bytes) and step index (2 bytes)
        predictedSample = pcmSamples[0].toInt()
        outBytes[0] = (predictedSample and 0xFF).toByte()
        outBytes[1] = ((predictedSample shr 8) and 0xFF).toByte()
        outBytes[2] = (stepIndex and 0xFF).toByte()
        outBytes[3] = 0

        var bytePos = 4

        for (i in pcmSamples.indices) {
            val sample = pcmSamples[i].toInt()
            val diff = sample - predictedSample
            var delta = 0
            if (diff < 0) {
                delta = 8
            }

            var absDiff = abs(diff)
            val step = STEP_TABLE[stepIndex]

            var vpdiff = step shr 3
            if (absDiff >= step) {
                delta = delta or 4
                absDiff -= step
                vpdiff += step
            }
            if (absDiff >= (step shr 1)) {
                delta = delta or 2
                absDiff -= (step shr 1)
                vpdiff += (step shr 1)
            }
            if (absDiff >= (step shr 2)) {
                delta = delta or 1
                vpdiff += (step shr 2)
            }

            if ((delta and 8) != 0) {
                predictedSample -= vpdiff
            } else {
                predictedSample += vpdiff
            }

            predictedSample = predictedSample.coerceIn(-32768, 32767)

            stepIndex += INDEX_TABLE[delta and 0x07]
            stepIndex = stepIndex.coerceIn(0, 88)

            if (bufferStep) {
                outBytes[bytePos++] = ((delta shl 4) or (outputByte and 0x0F)).toByte()
                bufferStep = false
            } else {
                outputByte = delta and 0x0F
                bufferStep = true
            }
        }

        if (bufferStep && bytePos < outBytes.size) {
            outBytes[bytePos] = (outputByte and 0x0F).toByte()
        }

        return outBytes
    }

    override fun decode(encodedData: ByteArray): ShortArray {
        if (encodedData.size < 4) return ShortArray(0)

        var predictedSample = (encodedData[0].toInt() and 0xFF) or (encodedData[1].toInt() shl 8)
        // Sign extension for 16-bit short
        if ((predictedSample and 0x8000) != 0) {
            predictedSample = predictedSample or -0x10000
        }

        var stepIndex = encodedData[2].toInt() and 0xFF
        stepIndex = stepIndex.coerceIn(0, 88)

        val numSamples = (encodedData.size - 4) * 2
        val pcm = ShortArray(numSamples)
        var samplePos = 0

        for (i in 4 until encodedData.size) {
            val byteVal = encodedData[i].toInt() and 0xFF

            // Lower nibble
            val delta1 = byteVal and 0x0F
            var step = STEP_TABLE[stepIndex]
            var vpdiff = step shr 3
            if ((delta1 and 4) != 0) vpdiff += step
            if ((delta1 and 2) != 0) vpdiff += (step shr 1)
            if ((delta1 and 1) != 0) vpdiff += (step shr 2)

            if ((delta1 and 8) != 0) {
                predictedSample -= vpdiff
            } else {
                predictedSample += vpdiff
            }
            predictedSample = predictedSample.coerceIn(-32768, 32767)
            stepIndex = (stepIndex + INDEX_TABLE[delta1 and 0x07]).coerceIn(0, 88)
            pcm[samplePos++] = predictedSample.toShort()

            // Upper nibble
            if (samplePos < numSamples) {
                val delta2 = (byteVal shr 4) and 0x0F
                step = STEP_TABLE[stepIndex]
                vpdiff = step shr 3
                if ((delta2 and 4) != 0) vpdiff += step
                if ((delta2 and 2) != 0) vpdiff += (step shr 1)
                if ((delta2 and 1) != 0) vpdiff += (step shr 2)

                if ((delta2 and 8) != 0) {
                    predictedSample -= vpdiff
                } else {
                    predictedSample += vpdiff
                }
                predictedSample = predictedSample.coerceIn(-32768, 32767)
                stepIndex = (stepIndex + INDEX_TABLE[delta2 and 0x07]).coerceIn(0, 88)
                pcm[samplePos++] = predictedSample.toShort()
            }
        }

        return pcm
    }
}

class PcmAudioCodec : AudioCodec {
    override fun encode(pcmSamples: ShortArray): ByteArray {
        val bytes = ByteArray(pcmSamples.size * 2)
        for (i in pcmSamples.indices) {
            val s = pcmSamples[i].toInt()
            bytes[i * 2] = (s and 0xFF).toByte()
            bytes[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        return bytes
    }

    override fun decode(encodedData: ByteArray): ShortArray {
        val numSamples = encodedData.size / 2
        val pcm = ShortArray(numSamples)
        for (i in 0 until numSamples) {
            val low = encodedData[i * 2].toInt() and 0xFF
            val high = encodedData[i * 2 + 1].toInt()
            pcm[i] = ((high shl 8) or low).toShort()
        }
        return pcm
    }
}
