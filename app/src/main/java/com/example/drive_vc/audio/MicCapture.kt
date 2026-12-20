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

    private var audioRecord: AudioRecord? = null
    private var isRecording = false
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
            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                channelConfig,
                audioFormat,
                bufferSize
            )

            if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "AudioRecord failed to initialize")
                return
            }

            audioRecord?.startRecording()
            isRecording = true
            Log.d(TAG, "MicCapture started recording audio (16kHz 20ms frames)")

            scope.launch {
                val pcmBuffer = ShortArray(frameSizeSamples)
                val silenceBuffer = ShortArray(frameSizeSamples)

                while (isRecording) {
                    val readSamples = audioRecord?.read(pcmBuffer, 0, frameSizeSamples) ?: -1
                    if (readSamples > 0) {
                        val frameToEncode = if (isMuted) silenceBuffer else pcmBuffer
                        val encodedFrame = codec.encode(frameToEncode)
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
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping AudioRecord", e)
        }
        audioRecord = null
    }

    companion object {
        private const val TAG = "MicCapture"
    }
}
