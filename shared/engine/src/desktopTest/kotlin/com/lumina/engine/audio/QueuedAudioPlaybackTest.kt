package com.lumina.engine.audio

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class QueuedAudioPlaybackTest {
    @Test fun stopCancelsQueuedAudioAndClosesEachGenerationsSinkOnce() {
        val opened = AtomicInteger()
        val closed = AtomicInteger()
        val writing = CountDownLatch(1)
        val released = CountDownLatch(1)
        val restarted = CountDownLatch(1)
        val player = QueuedAudioPlayback { _, _ ->
            val generation = opened.incrementAndGet()
            object : PcmSink {
                override fun write(samples: ByteArray) {
                    if (generation == 1) {
                        writing.countDown()
                        released.await()
                    } else {
                        restarted.countDown()
                    }
                }
                override fun close() {
                    closed.incrementAndGet()
                    released.countDown()
                }
            }
        }
        player.play(byteArrayOf(1), 48_000, 2)
        assertTrue(writing.await(2, TimeUnit.SECONDS))
        repeat(100) { player.play(byteArrayOf(2), 48_000, 2) }
        assertTrue(player.diagnostics().droppedBuffers > 0)
        player.stop()
        assertEquals(1, closed.get())
        player.play(byteArrayOf(3), 48_000, 2)
        assertTrue(restarted.await(2, TimeUnit.SECONDS))
        player.stop()
        assertEquals(2, closed.get())
        assertEquals(2, opened.get())
    }

    @Test fun stopDuringDeviceOpenClosesLateDeviceWithoutWriting() {
        val opening = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val writes = AtomicInteger()
        val player = QueuedAudioPlayback { _, _ ->
            opening.countDown()
            while (finish.count > 0) {
                try {
                    finish.await()
                } catch (_: InterruptedException) { }
            }
            object : PcmSink {
                override fun write(samples: ByteArray) {
                    writes.incrementAndGet()
                }
                override fun close() {
                    closed.countDown()
                }
            }
        }
        player.play(byteArrayOf(1), 48_000, 2)
        assertTrue(opening.await(2, TimeUnit.SECONDS))
        player.stop()
        finish.countDown()
        assertTrue(closed.await(2, TimeUnit.SECONDS))
        assertEquals(0, writes.get())
    }
}
