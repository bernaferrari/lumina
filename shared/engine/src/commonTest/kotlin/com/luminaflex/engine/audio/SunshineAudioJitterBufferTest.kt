package com.luminaflex.engine.audio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SunshineAudioJitterBufferTest {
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
        assertTrue(buffer.offer(packet(960))) // 20 ms at 48 kHz

        assertEquals(listOf(0L), buffer.drain(0).map { it.rtpTimestamp })
        assertTrue(buffer.drain(10_000).isEmpty())
        assertEquals(listOf(960L), buffer.drain(20_000).map { it.rtpTimestamp })
    }

    @Test
    fun queueDropsOldestDecodedPcmAtPacketOrByteLimit() {
        val buffer = SunshineAudioJitterBuffer(maxPackets = 2, maxBytes = 16, maxPacketBytes = 16)
        assertTrue(buffer.offer(packet(0, bytes = 8)))
        assertTrue(buffer.offer(packet(960, bytes = 8)))
        assertTrue(buffer.offer(packet(1920, bytes = 8)))

        assertEquals(2, buffer.stats().queuedPackets)
        assertEquals(16, buffer.stats().queuedBytes)
        assertEquals(1, buffer.stats().droppedPackets)
        assertEquals(listOf(960L), buffer.drain(0).map { it.rtpTimestamp })
    }

    @Test
    fun duplicateAndMalformedPacketsAreDroppedWithoutGrowingQueue() {
        val buffer = SunshineAudioJitterBuffer(maxPackets = 4, maxBytes = 32, maxPacketBytes = 16)
        assertTrue(buffer.offer(packet(0)))
        assertFalse(buffer.offer(packet(0, sequence = 2)))
        assertFalse(buffer.offer(packet(960, bytes = 17)))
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
}
