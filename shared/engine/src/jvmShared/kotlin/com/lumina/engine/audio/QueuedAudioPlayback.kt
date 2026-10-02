package com.lumina.engine.audio

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal interface PcmSink : AutoCloseable {
    fun write(samples: ByteArray)
}

/** Each generation owns its queue, worker and device; old workers cannot reopen a new sink. */
internal class QueuedAudioPlayback(private val open: (Int, Int) -> PcmSink) {
    private data class Pcm(val samples: ByteArray, val rate: Int, val channels: Int)
    private var worker: Worker? = null
    private val drops = AtomicLong()
    private val failures = AtomicLong()
    private val failed = AtomicBoolean()

    @Volatile private var error: String? = null

    @Synchronized fun start() {
        if (failed.get()) return
        if (worker == null) worker = Worker().also { it.thread.start() }
    }

    @Synchronized fun play(samples: ByteArray, rate: Int, channels: Int) {
        start()
        val current = worker ?: return
        val pcm = Pcm(samples, rate, channels.coerceIn(1, 2))
        if (!current.queue.offer(pcm)) {
            // Preserve recent sound under pressure instead of playing a long
            // backlog after the device becomes available again.
            if (current.queue.poll() != null) drops.incrementAndGet()
            if (!current.queue.offer(pcm)) drops.incrementAndGet()
        }
    }

    fun stop() {
        val old = synchronized(this) {
            failed.set(false)
            error = null
            worker.also { worker = null }
        } ?: return
        old.cancel()
    }

    fun diagnostics() = AudioPlaybackDiagnostics(droppedBuffers = drops.get(), sinkFailures = failures.get(), error = error)

    private inner class Worker {
        val queue = ArrayBlockingQueue<Pcm>(16)
        val thread = Thread(::run, "lumina-remote-audio").apply { isDaemon = true }
        private val stopped = AtomicBoolean()
        private var sink: PcmSink? = null
        private var rate = 0
        private var channels = 0

        fun cancel() {
            stopped.set(true)
            queue.clear()
            // Device close unblocks a blocking write. Ownership is transferred
            // under this lock so cancellation and finally never close twice.
            releaseSink()
            thread.interrupt()
        }

        private fun releaseSink() {
            val old = synchronized(this) { sink.also { sink = null } }
            runCatching { old?.close() }
        }

        private fun run() {
            try {
                while (!stopped.get()) {
                    val pcm = queue.take()
                    if (stopped.get()) break
                    if (sink == null || rate != pcm.rate || channels != pcm.channels) {
                        releaseSink()
                        val opened = open(pcm.rate, pcm.channels)
                        synchronized(this) {
                            if (stopped.get()) {
                                opened.close()
                                return
                            }
                            sink = opened
                            rate = pcm.rate
                            channels = pcm.channels
                        }
                    }
                    val output = synchronized(this) { sink } ?: continue
                    output.write(pcm.samples)
                }
            } catch (_: InterruptedException) {
                // stop() interrupts queue.take after closing any active device.
            } catch (_: Exception) {
                synchronized(this@QueuedAudioPlayback) {
                    if (!stopped.get() && worker === this) {
                        failed.set(true)
                        failures.incrementAndGet()
                        error = "Audio playback is unavailable. Reconnect to retry."
                    }
                }
            } finally {
                stopped.set(true)
                queue.clear()
                releaseSink()
                synchronized(this@QueuedAudioPlayback) {
                    if (worker === this) worker = null
                }
            }
        }
    }
}
