package com.lumina.engine.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack

actual class RemoteAudioPlayer actual constructor() {
    private val playback = QueuedAudioPlayback { rate, channels ->
        val mask = if (channels == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val minimum = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        check(minimum > 0) { "Unsupported audio format" }
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
            )
            .setAudioFormat(
                AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build(),
            )
            .setBufferSizeInBytes(
                run {
                    val frameBytes = 2 * channels
                    val targetBytes = minimum.coerceAtLeast(rate * frameBytes / 20)
                    ((targetBytes + frameBytes - 1) / frameBytes) * frameBytes
                },
            )
            .build()
        try {
            check(track.state == AudioTrack.STATE_INITIALIZED) { "Audio device initialization failed" }
            track.play()
        } catch (error: Exception) {
            track.release()
            throw error
        }
        object : PcmSink {
            override fun write(samples: ByteArray) {
                check(track.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING) == samples.size) { "Incomplete audio write" }
            }
            override fun close() {
                try {
                    track.pause()
                    track.flush()
                } finally {
                    track.release()
                }
            }
        }
    }
    actual fun start(sampleRate: Int, channels: Int) = playback.start()
    actual fun playPcm(samples: ByteArray, sampleRate: Int, channels: Int) = playback.play(samples, sampleRate, channels)
    actual fun diagnostics() = playback.diagnostics()
    actual fun stop() = playback.stop()
}
