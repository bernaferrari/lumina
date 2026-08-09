package com.luminaflex.engine.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack

actual class RemoteAudioPlayer actual constructor() {
    private var track: AudioTrack? = null
    private var activeSampleRate = 48_000
    private var activeChannels = 2

    actual fun start(sampleRate: Int, channels: Int) {
        stop()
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

    actual fun playPcm(samples: ByteArray, sampleRate: Int, channels: Int) {
        if (track == null || sampleRate != activeSampleRate || channels != activeChannels) {
            start(sampleRate, channels)
        }
        track?.write(samples, 0, samples.size)
    }

    actual fun stop() {
        track?.run {
            stop()
            release()
        }
        track = null
    }
}
