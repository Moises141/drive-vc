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

    @Volatile
    private var audioTrack: AudioTrack? = null
    @Volatile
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
                val track = AudioTrack(
                    audioAttributes,
                    format,
                    bufferSize,
                    AudioTrack.MODE_STREAM,
                    AudioManager.AUDIO_SESSION_ID_GENERATE
                )

                if (track.state != AudioTrack.STATE_INITIALIZED) {
                    Log.e(TAG, "AudioTrack failed to initialize")
                    try {
                        track.release()
                    } catch (e: Exception) {
                        Log.e(TAG, "Error releasing failed AudioTrack", e)
                    }
                    audioTrack = null
                    return
                }

                audioTrack = track
                track.play()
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
        val track = audioTrack ?: return
        if (!isPlaying) return
        try {
            val pcmShorts = codec.decode(encodedData)
            if (pcmShorts.isNotEmpty()) {
                track.write(pcmShorts, 0, pcmShorts.size)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error playing audio frame", e)
        }
    }

    fun playPcmFrame(pcmShorts: ShortArray) {
        if (!isPlaying || audioTrack == null) {
            start()
        }
        val track = audioTrack ?: return
        if (!isPlaying) return
        try {
            if (pcmShorts.isNotEmpty()) {
                track.write(pcmShorts, 0, pcmShorts.size)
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
        val track = audioTrack
        audioTrack = null
        try {
            track?.stop()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping AudioTrack", e)
        } finally {
            try {
                track?.release()
            } catch (e: Exception) {
                Log.e(TAG, "Error releasing AudioTrack", e)
            }
        }
    }

    companion object {
        private const val TAG = "Speaker"
    }
}
