package com.lumina.engine.audio

import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.SourceDataLine

actual class RemoteAudioPlayer actual constructor() {
    private val playback = QueuedAudioPlayback { rate, channels ->
        val format = AudioFormat(rate.toFloat(), 16, channels, true, false)
        val line = AudioSystem.getLine(DataLine.Info(SourceDataLine::class.java, format)) as SourceDataLine
        try {
            line.open(format)
            line.start()
        } catch (error: Exception) {
            line.close()
            throw error
        }
        object : PcmSink {
            override fun write(samples: ByteArray) {
                check(line.write(samples, 0, samples.size) == samples.size) { "Incomplete audio write" }
            }
            override fun close() {
                line.stop()
                line.flush()
                line.close()
            }
        }
    }
    actual fun start(sampleRate: Int, channels: Int) = playback.start()
    actual fun playPcm(samples: ByteArray, sampleRate: Int, channels: Int) = playback.play(samples, sampleRate, channels)
    actual fun diagnostics() = playback.diagnostics()
    actual fun stop() = playback.stop()
}
