package com.luminaflex.engine.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlinx.coroutines.channels.Channel

actual class RemoteAudioPlayer actual constructor() {
    /** PCM frame awaiting playback, tagged with its format. */
    private data class Pcm(val samples: ByteArray, val sampleRate: Int, val channels: Int)

    private var pcmQueue = Channel<Pcm>(capacity = 64)
    private var track: AudioTrack? = null
    private var activeSampleRate = 48_000
    private var activeChannels = 2
    private var started = false

    private companion object {
        private const val POLL_IDLE_MS = 10L
    }

    @Synchronized
    private fun ensureTrack(sampleRate: Int, channels: Int) {
        if (track != null && sampleRate == activeSampleRate && channels == activeChannels) return
        track?.run {
            stop()
            release()
        }
        activeSampleRate = sampleRate
        activeChannels = channels.coerceIn(1, 2)
        val channelMask =
            if (activeChannels >= 2) {
                AudioFormat.CHANNEL_OUT_STEREO
            } else {
                AudioFormat.CHANNEL_OUT_MONO
            }
        val minBuffer =
            AudioTrack
                .getMinBufferSize(
                    sampleRate,
                    channelMask,
                    AudioFormat.ENCODING_PCM_16BIT,
                ).coerceAtLeast(sampleRate / 10)
        track =
            AudioTrack
                .Builder()
                .setAudioAttributes(
                    AudioAttributes
                        .Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                ).setAudioFormat(
                    AudioFormat
                        .Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelMask)
                        .build(),
                ).setBufferSizeInBytes(minBuffer)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
                .apply { play() }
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
            ensureTrack(pcm.sampleRate, pcm.channels)
            val output = track ?: continue
            runCatching { output.write(pcm.samples, 0, pcm.samples.size) }
        }
    }

    actual fun start(sampleRate: Int, channels: Int) {
        synchronized(this) {
            if (!started) {
                started = true
                val queue = pcmQueue
                Thread({ writeLoop(queue) }, "lumina-remote-audio").apply {
                    isDaemon = true
                    start()
                }
            }
            ensureTrack(sampleRate, channels.coerceIn(1, 2))
        }
    }

    actual fun playPcm(samples: ByteArray, sampleRate: Int, channels: Int) {
        start(sampleRate, channels)
        pcmQueue.trySend(Pcm(samples, sampleRate, channels))
    }

    actual fun stop() {
        val queue =
            synchronized(this) {
                if (!started) return
                started = false
                track?.run {
                    stop()
                    release()
                }
                track = null
                val old = pcmQueue
                // Fresh queue so a later start() gets a working consumer again.
                pcmQueue = Channel(capacity = 64)
                old
            }
        // Unblocks the audio thread after it finishes any in-flight write.
        queue.close()
    }
}
