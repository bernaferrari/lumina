package com.luminaflex.engine.audio

import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.SourceDataLine

actual class RemoteAudioPlayer actual constructor() {
    private var line: SourceDataLine? = null
    private var activeSampleRate = 48_000
    private var activeChannels = 2

    actual fun start(sampleRate: Int, channels: Int) {
        stop()
        activeSampleRate = sampleRate
        activeChannels = channels.coerceIn(1, 2)
        val format =
            AudioFormat(
                sampleRate.toFloat(),
                16,
                activeChannels,
                true,
                false,
            )
        line =
            runCatching {
                val info = DataLine.Info(SourceDataLine::class.java, format)
                (AudioSystem.getLine(info) as SourceDataLine).apply {
                    open(format)
                    start()
                }
            }.getOrNull()
    }

    actual fun playPcm(samples: ByteArray, sampleRate: Int, channels: Int) {
        if (line == null || sampleRate != activeSampleRate || channels != activeChannels) {
            start(sampleRate, channels)
        }
        val output = line ?: return
        runCatching { output.write(samples, 0, samples.size) }
    }

    actual fun stop() {
        line?.runCatching {
            drain()
            stop()
            close()
        }
        line = null
    }
}
