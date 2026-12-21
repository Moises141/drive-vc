package com.example.drive_vc.transport

import android.util.Log
import com.example.drive_vc.model.PacketType
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import java.io.OutputStream

/**
 * Dual-channel bounded outbound queue that strictly prioritizes control frames
 * over audio frames. Audio frames drop oldest on overflow (~480 ms at 20 ms/frame),
 * while control frames use a bounded non-dropping channel.
 */
internal class OutboundQueue(
    private val tag: String,
    controlCapacity: Int = DEFAULT_CONTROL_CAPACITY,
    audioCapacity: Int = DEFAULT_AUDIO_CAPACITY
) {
    private val controlChannel = Channel<ByteArray>(capacity = controlCapacity)
    private val audioChannel = Channel<ByteArray>(
        capacity = audioCapacity,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    fun enqueue(type: PacketType, frame: ByteArray): Boolean {
        return if (type == PacketType.AUDIO) {
            audioChannel.trySend(frame).isSuccess
        } else {
            val result = controlChannel.trySend(frame)
            if (!result.isSuccess && !result.isClosed) {
                Log.w(tag, "Control outbound queue full; failed to enqueue $type frame")
            }
            result.isSuccess
        }
    }

    suspend fun drainTo(outputStream: OutputStream) {
        var controlClosed = false
        var audioClosed = false
        while (!controlClosed || !audioClosed) {
            if (!controlClosed) {
                val controlResult = controlChannel.tryReceive()
                if (controlResult.isSuccess) {
                    outputStream.write(controlResult.getOrThrow())
                    outputStream.flush()
                    continue
                }
                if (controlResult.isClosed) {
                    controlClosed = true
                    continue
                }
            }
            if (!audioClosed) {
                val audioResult = audioChannel.tryReceive()
                if (audioResult.isSuccess) {
                    outputStream.write(audioResult.getOrThrow())
                    outputStream.flush()
                    continue
                }
                if (audioResult.isClosed) {
                    audioClosed = true
                    continue
                }
            }
            val nextFrame: ByteArray? = select {
                if (!controlClosed) {
                    controlChannel.onReceiveCatching { result ->
                        val frame = result.getOrNull()
                        if (frame == null) controlClosed = true
                        frame
                    }
                }
                if (!audioClosed) {
                    audioChannel.onReceiveCatching { result ->
                        val frame = result.getOrNull()
                        if (frame == null) audioClosed = true
                        frame
                    }
                }
            }
            if (nextFrame != null) {
                outputStream.write(nextFrame)
                outputStream.flush()
            }
        }
    }

    /**
     * Cancels queued audio so stale voice frames do not delay shutdown packets,
     * while closing the control channel gracefully so pending control frames flush.
     */
    fun closeForFlush() {
        audioChannel.cancel()
        controlChannel.close()
    }

    fun closeImmediately() {
        controlChannel.cancel()
        audioChannel.cancel()
    }

    companion object {
        const val DEFAULT_CONTROL_CAPACITY = 32
        const val DEFAULT_AUDIO_CAPACITY = 24
    }
}
