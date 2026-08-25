package com.luminaflex.engine.audio

import kotlinx.coroutines.channels.Channel
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.SourceDataLine

actual class RemoteAudioPlayer actual constructor() {
    /** PCM frame awaiting playback, tagged with its format. */
    private data class Pcm(val samples: ByteArray, val sampleRate: Int, val channels: Int)

    private var commands = Channel<Pcm>(capacity = 64)
    private var line: SourceDataLine? = null
    private var activeSampleRate = 48_000
    private var activeChannels = 2
    private var started = false

    private companion object {
        private const val POLL_IDLE_MS = 10L
    }

    private fun writeLoop(queue: Channel<Pcm>) {
        while (true) {
            // Polls the queue from this blocking thread; a closed channel ends
            // the loop after any queued frames have been drained.
            val result = queue.tryReceive()
            val pcm = result.getOrNull()
            if (pcm == null) {
                if (result.isClosed) return
                Thread.sleep(POLL_IDLE_MS)
                continue
            }
            if (line == null || pcm.sampleRate != activeSampleRate || pcm.channels != activeChannels) {
                line?.runCatching {
                    stop()
                    close()
                }
                activeSampleRate = pcm.sampleRate
                activeChannels = pcm.channels.coerceIn(1, 2)
                line = openLine(pcm.sampleRate, activeChannels)
            }
            val output = line ?: continue
            runCatching { output.write(pcm.samples, 0, pcm.samples.size) }
        }
    }

    private fun openLine(sampleRate: Int, channels: Int): SourceDataLine? = runCatching {
        val format =
            AudioFormat(
                sampleRate.toFloat(),
                16,
                channels,
                true,
                false,
            )
        val info = DataLine.Info(SourceDataLine::class.java, format)
        (AudioSystem.getLine(info) as SourceDataLine).apply {
            open(format)
            start()
        }
    }.getOrNull()

    actual fun start(sampleRate: Int, channels: Int) {
        synchronized(this) {
            if (!started) {
                started = true
                val queue = commands
                Thread({ writeLoop(queue) }, "lumina-remote-audio").apply {
                    isDaemon = true
                    start()
                }
            }
        }
    }

    actual fun playPcm(samples: ByteArray, sampleRate: Int, channels: Int) {
        start(sampleRate, channels)
        commands.trySend(Pcm(samples, sampleRate, channels))
    }

    actual fun stop() {
        val queue =
            synchronized(this) {
                if (!started) return
                started = false
                val old = commands
                // Fresh queue so a later start() gets a working consumer again.
                commands = Channel(capacity = 64)
                old
            }
        // The audio thread drains remaining PCM (SourceDataLine.drain()
        // semantics), closes the line off Main, then exits on channel close.
        queue.close()
    }
}
