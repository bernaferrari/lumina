package com.luminaflex.engine.audio

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.util.concurrent.atomic.AtomicBoolean

actual class LocalAudioCapture actual constructor() {
    private var recorder: AudioRecord? = null
    private var thread: Thread? = null
    private val running = AtomicBoolean(false)

    actual fun start(sampleRate: Int, channels: Int, onPcm: (ByteArray) -> Unit) {
        stop()
        val channelMask = if (channels >= 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
        val minBuffer =
            AudioRecord
                .getMinBufferSize(
                    sampleRate,
                    channelMask,
                    AudioFormat.ENCODING_PCM_16BIT,
                ).coerceAtLeast(sampleRate)
        recorder =
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuffer * 2,
            )
        running.set(true)
        recorder?.startRecording()
        val capture = recorder ?: return
        thread =
            Thread {
                val buffer = ByteArray(minBuffer)
                while (running.get()) {
                    val read = capture.read(buffer, 0, buffer.size)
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
        recorder?.run {
            stop()
            release()
        }
        recorder = null
    }
}
