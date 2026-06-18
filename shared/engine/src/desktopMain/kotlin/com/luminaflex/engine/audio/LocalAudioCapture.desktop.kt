package com.luminaflex.engine.audio

import java.util.concurrent.atomic.AtomicBoolean
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.TargetDataLine

actual class LocalAudioCapture actual constructor() {
    private var line: TargetDataLine? = null
    private var thread: Thread? = null
    private val running = AtomicBoolean(false)

    actual fun start(sampleRate: Int, channels: Int, onPcm: (ByteArray) -> Unit) {
        stop()
        val format = AudioFormat(sampleRate.toFloat(), 16, channels.coerceIn(1, 2), true, false)
        val info = DataLine.Info(TargetDataLine::class.java, format)
        line = (AudioSystem.getLine(info) as TargetDataLine).apply {
            open(format)
            start()
        }
        running.set(true)
        val captureLine = line ?: return
        thread = Thread {
            val buffer = ByteArray(4096)
            while (running.get()) {
                val read = captureLine.read(buffer, 0, buffer.size)
                if (read > 0) {
                    onPcm(buffer.copyOf(read))
                }
            }
        }.apply {
            name = "lumina-mic-capture"
            isDaemon = true
            start()
        }
    }

    actual fun stop() {
        running.set(false)
        thread?.interrupt()
        thread = null
        line?.run {
            stop()
            close()
        }
        line = null
    }
}