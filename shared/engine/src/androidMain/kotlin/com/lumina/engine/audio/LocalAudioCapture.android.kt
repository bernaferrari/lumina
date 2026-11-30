package com.lumina.engine.audio

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.util.concurrent.atomic.AtomicBoolean

actual class LocalAudioCapture actual constructor() {
    private var recorder: AudioRecord? = null
    private var thread: Thread? = null
    private val running = AtomicBoolean(false)
    private var activeCaptureRunning: AtomicBoolean? = null

    actual fun start(sampleRate: Int, channels: Int, onPcm: (ByteArray) -> Unit) {
        stop()
        require(sampleRate in 8_000..192_000) { "Unsupported audio capture sample rate" }
        val channelCount = if (channels >= 2) 2 else 1
        val frameBytes = 2 * channelCount
        val channelMask = if (channelCount == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
        val rawMin = AudioRecord.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        require(rawMin > 0) { "Unsupported audio capture format" }
        val baseSize = rawMin.coerceAtLeast(sampleRate * frameBytes / 20)
        val minBuffer = ((baseSize + frameBytes - 1) / frameBytes) * frameBytes
        val capture =
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuffer * 2,
            )
        try {
            check(capture.state == AudioRecord.STATE_INITIALIZED) { "Audio capture initialization failed" }
            capture.startRecording()
            check(capture.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Audio capture failed to start" }
        } catch (error: Exception) {
            runCatching { capture.release() }
            throw error
        }
        val activeRunning = AtomicBoolean(true)
        activeCaptureRunning = activeRunning
        recorder = capture
        running.set(true)
        thread =
            Thread {
                val buffer = ByteArray(minBuffer)
                while (activeRunning.get()) {
                    val read = capture.read(buffer, 0, buffer.size)
                    if (read < 0) break
                    if (read > 0 && activeRunning.get()) {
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
        val retiredThread = thread
        val retiredRecorder = recorder
        val retiredRunning = activeCaptureRunning
        thread = null
        activeCaptureRunning = null
        recorder = null
        running.set(false)
        retiredRunning?.set(false)
        runCatching { retiredRecorder?.stop() }
        retiredThread?.interrupt()
        runCatching { retiredThread?.join(1_000) }
        runCatching { retiredRecorder?.release() }
    }
}
