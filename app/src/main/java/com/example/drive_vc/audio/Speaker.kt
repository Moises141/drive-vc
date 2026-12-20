package com.example.drive_vc.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.util.Log
import com.example.drive_vc.ble.DriveVcConstants

class Speaker(
    private val codec: AudioCodec = OpusAudioCodec()
) {

    private var audioTrack: AudioTrack? = null
    private var isPlaying = false

    fun start() {
        if (isPlaying) return

        val sampleRate = DriveVcConstants.AUDIO_SAMPLE_RATE
        val channelConfig = AudioFormat.CHANNEL_OUT_MONO
        val audioFormat = AudioFormat.ENCODING_PCM_16BIT

        val minBufferSize = AudioTrack.getMinBufferSize(sampleRate, channelConfig, audioFormat)
        val bufferSize = maxOf(minBufferSize, DriveVcConstants.SAMPLES_PER_FRAME * 2 * 4)

        try {
            val attrBuilder = AudioAttributes.Builder()
            attrBuilder.setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            attrBuilder.setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            val audioAttributes = attrBuilder.build()

            val formatBuilder = AudioFormat.Builder()
            formatBuilder.setSampleRate(sampleRate)
            formatBuilder.setChannelMask(channelConfig)
            formatBuilder.setEncoding(audioFormat)
            val format = formatBuilder.build()

            if (audioAttributes != null && format != null) {
                audioTrack = AudioTrack(
                    audioAttributes,
                    format,
                    bufferSize,
                    AudioTrack.MODE_STREAM,
                    AudioManager.AUDIO_SESSION_ID_GENERATE
                )

                audioTrack?.play()
                isPlaying = true
                Log.d(TAG, "Speaker started playing audio track")
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Error starting AudioTrack", e)
            stop()
        }
    }

    fun playAudioFrame(encodedData: ByteArray) {
        if (!isPlaying || audioTrack == null) {
            start()
        }
        try {
            val pcmShorts = codec.decode(encodedData)
            if (pcmShorts.isNotEmpty()) {
                audioTrack?.write(pcmShorts, 0, pcmShorts.size)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error playing audio frame", e)
        }
    }

    fun playPcmFrame(pcmShorts: ShortArray) {
        if (!isPlaying || audioTrack == null) {
            start()
        }
        try {
            if (pcmShorts.isNotEmpty()) {
                audioTrack?.write(pcmShorts, 0, pcmShorts.size)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error playing pcm frame", e)
        }
    }

    fun setVolume(volume: Float) {
        val clampedVolume = volume.coerceIn(0.0f, 1.0f)
        try {
            audioTrack?.setVolume(clampedVolume)
        } catch (e: Exception) {
            Log.e(TAG, "Error setting volume", e)
        }
    }

    fun stop() {
        isPlaying = false
        try {
            audioTrack?.stop()
            audioTrack?.release()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping AudioTrack", e)
        }
        audioTrack = null
    }

    companion object {
        private const val TAG = "Speaker"
    }
}
