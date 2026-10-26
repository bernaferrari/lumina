package com.lumina.engine.audio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SunshineAudioJitterBufferTest {
    @Test
    fun sunshineFiveMillisecondPacketsKeepTheirWireDeadlines() {
        val buffer = SunshineAudioJitterBuffer()
        buffer.offer(packet(0))
        buffer.offer(packet(5))
        buffer.offer(packet(10))
        buffer.drain(0)
        assertEquals(listOf(0L), buffer.drain(20_000).map { it.rtpTimestamp })
        assertEquals(listOf(5L), buffer.drain(25_000).map { it.rtpTimestamp })
        assertEquals(listOf(10L), buffer.drain(30_000).map { it.rtpTimestamp })
    }

    private fun packet(timestamp: Long, bytes: Int = 8, sequence: Int = timestamp.toInt()) = SunshineAudioPacket(
        sequence = sequence,
        rtpTimestamp = timestamp,
        sampleRate = 48_000,
        channels = 2,
        pcmS16le = ByteArray(bytes),
    )

    @Test
    fun futureAudioWaitsForItsRtpClockDeadline() {
        val buffer = SunshineAudioJitterBuffer(maxPackets = 4, maxBytes = 128, maxPacketBytes = 64)
        assertTrue(buffer.offer(packet(0)))
        assertTrue(buffer.offer(packet(20))) // 20 ms in Sunshine wire units

        assertTrue(buffer.drain(0).isEmpty())
        assertTrue(buffer.drain(19_999).isEmpty())
        assertEquals(listOf(0L), buffer.drain(20_000).map { it.rtpTimestamp })
        assertEquals(listOf(20L), buffer.drain(40_000).map { it.rtpTimestamp })
    }

    @Test
    fun queueDropsOldestDecodedPcmAtPacketOrByteLimit() {
        val buffer = SunshineAudioJitterBuffer(maxPackets = 2, maxBytes = 16, maxPacketBytes = 16)
        assertTrue(buffer.offer(packet(0, bytes = 8)))
        assertTrue(buffer.offer(packet(20, bytes = 8)))
        assertTrue(buffer.offer(packet(40, bytes = 8)))

        assertEquals(2, buffer.stats().queuedPackets)
        assertEquals(16, buffer.stats().queuedBytes)
        assertEquals(1, buffer.stats().droppedPackets)
        assertTrue(buffer.drain(0).isEmpty())
        assertEquals(listOf(20L), buffer.drain(20_000).map { it.rtpTimestamp })
    }

    @Test
    fun duplicateAndMalformedPacketsAreDroppedWithoutGrowingQueue() {
        val buffer = SunshineAudioJitterBuffer(maxPackets = 4, maxBytes = 32, maxPacketBytes = 16)
        assertTrue(buffer.offer(packet(0)))
        assertFalse(buffer.offer(packet(0, sequence = 2)))
        assertFalse(buffer.offer(packet(20, bytes = 17)))
        assertEquals(1, buffer.stats().queuedPackets)
        assertEquals(2, buffer.stats().droppedPackets)
    }

    @Test
    fun resetStartsAnewClockAndClearsQueuedBytes() {
        val buffer = SunshineAudioJitterBuffer(maxBytes = 32, maxPacketBytes = 16)
        assertTrue(buffer.offer(packet(0)))
        buffer.reset()
        assertEquals(0, buffer.stats().queuedPackets)
        assertEquals(0, buffer.stats().queuedBytes)
        assertTrue(buffer.offer(packet(0)))
    }

    @Test
    fun rtpTimestampWrapDoesNotRewindTheAudioClock() {
        val buffer = SunshineAudioJitterBuffer(maxBytes = 32, maxPacketBytes = 16)
        assertTrue(buffer.offer(packet(0xfffffff0L)))
        assertTrue(buffer.offer(packet(0x00000004L))) // +20 milliseconds after wrap

        assertTrue(buffer.drain(0).isEmpty())
        assertEquals(listOf(0xfffffff0L), buffer.drain(20_000).map { it.rtpTimestamp })
        assertEquals(listOf(0x00000004L), buffer.drain(40_000).map { it.rtpTimestamp })
    }

    @Test
    fun formatChangeIsDroppedUntilTheClockIsReset() {
        val buffer = SunshineAudioJitterBuffer(maxBytes = 32, maxPacketBytes = 16)
        assertTrue(buffer.offer(packet(0)))
        assertFalse(buffer.offer(packet(20).copy(sampleRate = 24_000)))
        assertEquals(1, buffer.stats().queuedPackets)

        buffer.reset()
        assertTrue(buffer.offer(packet(0).copy(sampleRate = 24_000)))
    }

    @Test fun partialPcmFramesAreRejectedBeforeTheyEstablishTheFormat() {
        val buffer = SunshineAudioJitterBuffer()
        assertFalse(buffer.offer(packet(0, bytes = 3)))
        assertFalse(buffer.offer(packet(1, bytes = 6)))
        assertTrue(buffer.offer(packet(2, bytes = 4).copy(channels = 1)))
        assertEquals(2, buffer.stats().droppedPackets)
    }

    @Test fun aLatePacketCannotEvictNewerAudioFromAFullBuffer() {
        val buffer = SunshineAudioJitterBuffer(maxPackets = 2)
        assertTrue(buffer.offer(packet(20)))
        assertTrue(buffer.offer(packet(40)))
        assertFalse(buffer.offer(packet(0)))
        buffer.drain(0)
        assertEquals(listOf(20L), buffer.drain(20_000).map { it.rtpTimestamp })
        assertEquals(listOf(40L), buffer.drain(40_000).map { it.rtpTimestamp })
    }

    @Test fun rejectedLargeLatePacketDoesNotPartiallyEvictTheQueue() {
        val buffer = SunshineAudioJitterBuffer(maxBytes = 16, maxPacketBytes = 16)
        assertTrue(buffer.offer(packet(0, bytes = 4)))
        assertTrue(buffer.offer(packet(20, bytes = 8)))
        assertFalse(buffer.offer(packet(10, bytes = 12)))
        assertEquals(12, buffer.stats().queuedBytes)
        buffer.drain(0)
        assertEquals(listOf(0L), buffer.drain(20_000).map { it.rtpTimestamp })
        assertEquals(listOf(20L), buffer.drain(40_000).map { it.rtpTimestamp })
    }

    @Test fun outOfOrderAudioIsStillAcceptedWhenItFits() {
        val buffer = SunshineAudioJitterBuffer()
        assertTrue(buffer.offer(packet(20)))
        assertTrue(buffer.offer(packet(0)))
        buffer.drain(0)
        assertEquals(listOf(0L), buffer.drain(20_000).map { it.rtpTimestamp })
        assertEquals(listOf(20L), buffer.drain(40_000).map { it.rtpTimestamp })
    }
}
