package com.example.drive_vc.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import com.example.drive_vc.ble.DriveVcConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MicCapture(
    private val codec: AudioCodec = OpusAudioCodec()
) {

    @Volatile
    private var audioRecord: AudioRecord? = null
    @Volatile
    private var isRecording = false
    @Volatile
    private var isMuted = false

    private val captureJob = Job()
    private val scope = CoroutineScope(Dispatchers.IO + captureJob)

    var onAudioCaptured: ((ByteArray) -> Unit)? = null

    @SuppressLint("MissingPermission")
    fun startRecording() {
        if (isRecording) return

        val sampleRate = DriveVcConstants.AUDIO_SAMPLE_RATE
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val audioFormat = AudioFormat.ENCODING_PCM_16BIT

        val minBufferSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
        val frameSizeSamples = DriveVcConstants.SAMPLES_PER_FRAME // 320 samples for 20ms at 16kHz
        val bufferSize = maxOf(minBufferSize, frameSizeSamples * 2 * 4)

        try {
            val record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                channelConfig,
                audioFormat,
                bufferSize
            )

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "AudioRecord failed to initialize")
                try {
                    record.release()
                } catch (e: Exception) {
                    Log.e(TAG, "Error releasing failed AudioRecord", e)
                }
                audioRecord = null
                return
            }

            audioRecord = record
            record.startRecording()
            isRecording = true
            Log.d(TAG, "MicCapture started recording audio (16kHz 20ms frames)")

            scope.launch {
                val pcmBuffer = ShortArray(frameSizeSamples)

                while (isRecording && audioRecord === record) {
                    val readSamples = record.read(pcmBuffer, 0, frameSizeSamples)
                    if (readSamples > 0) {
                        // Continue draining AudioRecord while muted, but skip encoding/sending silence
                        if (isMuted) continue

                        if (readSamples < frameSizeSamples) {
                            pcmBuffer.fill(0, readSamples, frameSizeSamples)
                        }
                        val encodedFrame = codec.encode(pcmBuffer)
                        onAudioCaptured?.invoke(encodedFrame)
                    }
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Error starting MicCapture", e)
            stopRecording()
        }
    }

    fun setMuted(muted: Boolean) {
        isMuted = muted
    }

    fun stopRecording() {
        isRecording = false
        val record = audioRecord
        audioRecord = null
        try {
            record?.stop()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping AudioRecord", e)
        } finally {
            try {
                record?.release()
            } catch (e: Exception) {
                Log.e(TAG, "Error releasing AudioRecord", e)
            }
        }
    }

    companion object {
        private const val TAG = "MicCapture"
    }
}
