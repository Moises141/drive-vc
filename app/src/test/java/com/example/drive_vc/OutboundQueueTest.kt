package com.example.drive_vc

import com.example.drive_vc.model.Packet
import com.example.drive_vc.model.PacketType
import com.example.drive_vc.transport.OutboundQueue
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class OutboundQueueTest {

    private fun readAllPackets(bytes: ByteArray): List<Packet> {
        val input = ByteArrayInputStream(bytes)
        val packets = mutableListOf<Packet>()
        while (input.available() > 0) {
            packets += Packet.readFromStream(input)
        }
        return packets
    }

    @Test
    fun controlFramesPreemptAudioAndAudioDropsOldestWithoutEvictingControl() = runBlocking {
        val queue = OutboundQueue(tag = "TestQueue", controlCapacity = 4, audioCapacity = 3)

        val joinAccept = Packet(PacketType.JOIN_ACCEPT, "host", sequenceNumber = 1L)
        val memberList = Packet(PacketType.MEMBER_LIST, "host", sequenceNumber = 2L)

        // Enqueue 5 audio frames (capacity 3 -> oldest two, seq 10 and 11, should be dropped)
        assertTrue(queue.enqueue(PacketType.AUDIO, Packet(PacketType.AUDIO, "a", 10L).toByteArray()))
        assertTrue(queue.enqueue(PacketType.AUDIO, Packet(PacketType.AUDIO, "a", 11L).toByteArray()))
        assertTrue(queue.enqueue(PacketType.AUDIO, Packet(PacketType.AUDIO, "a", 12L).toByteArray()))
        assertTrue(queue.enqueue(PacketType.AUDIO, Packet(PacketType.AUDIO, "a", 13L).toByteArray()))
        assertTrue(queue.enqueue(PacketType.AUDIO, Packet(PacketType.AUDIO, "a", 14L).toByteArray()))

        // Enqueue control frames after audio burst
        assertTrue(queue.enqueue(PacketType.JOIN_ACCEPT, joinAccept.toByteArray()))
        assertTrue(queue.enqueue(PacketType.MEMBER_LIST, memberList.toByteArray()))

        // Close both channels once all 5 expected frames (2 control + 3 newest audio) have flushed
        val out = ByteArrayOutputStream()
        val drainStream = object : java.io.OutputStream() {
            override fun write(b: Int) = out.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
            override fun flush() {
                if (readAllPackets(out.toByteArray()).size == 5) {
                    queue.closeImmediately()
                }
            }
        }
        queue.drainTo(drainStream)

        val drained = readAllPackets(out.toByteArray())
        assertEquals(5, drained.size)
        // Control frames strictly first
        assertEquals(PacketType.JOIN_ACCEPT, drained[0].type)
        assertEquals(PacketType.MEMBER_LIST, drained[1].type)
        // Only the 3 newest audio frames survive
        assertEquals(listOf(12L, 13L, 14L), drained.drop(2).map { it.sequenceNumber })
    }

    @Test
    fun closeForFlushDrainsControlAndDropsStaleAudio() = runBlocking {
        val queue = OutboundQueue(tag = "TestQueue", controlCapacity = 4, audioCapacity = 4)
        assertTrue(queue.enqueue(PacketType.AUDIO, Packet(PacketType.AUDIO, "a", 1L).toByteArray()))
        assertTrue(queue.enqueue(PacketType.AUDIO, Packet(PacketType.AUDIO, "a", 2L).toByteArray()))
        assertTrue(queue.enqueue(PacketType.LEAVE, Packet(PacketType.LEAVE, "a", 3L).toByteArray()))

        queue.closeForFlush()

        val out = ByteArrayOutputStream()
        queue.drainTo(out)

        val drained = readAllPackets(out.toByteArray())
        assertEquals(1, drained.size)
        assertEquals(PacketType.LEAVE, drained[0].type)
    }

    @Test
    fun controlChannelRefusesOverflowInsteadOfDroppingExistingFrames() = runBlocking {
        val queue = OutboundQueue(tag = "TestQueue", controlCapacity = 2, audioCapacity = 2)
        assertTrue(queue.enqueue(PacketType.MEMBER_LIST, Packet(PacketType.MEMBER_LIST, "h", 1L).toByteArray()))
        assertTrue(queue.enqueue(PacketType.MEMBER_LIST, Packet(PacketType.MEMBER_LIST, "h", 2L).toByteArray()))
        // 3rd control frame must be refused (false) rather than evicting frame 1
        assertFalse(queue.enqueue(PacketType.LEAVE, Packet(PacketType.LEAVE, "h", 3L).toByteArray()))

        queue.closeForFlush()
        val out = ByteArrayOutputStream()
        queue.drainTo(out)

        val drained = readAllPackets(out.toByteArray())
        assertEquals(listOf(1L, 2L), drained.map { it.sequenceNumber })
    }
}
