package com.lumina.engine.host

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import java.util.concurrent.atomic.AtomicBoolean

class AndroidHostAudioCapture {
    private class Playback(val recorder: AudioRecord) {
        val running = AtomicBoolean(true)
        lateinit var thread: Thread
    }

    private var playback: Playback? = null

    fun start(projection: MediaProjection, onPcm: (ByteArray) -> Unit, onFailure: () -> Unit) {
        stop()
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)

        val sampleRate = 48_000
        val channelMask = AudioFormat.CHANNEL_IN_STEREO
        val playbackConfig =
            AudioPlaybackCaptureConfiguration
                .Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
        val format =
            AudioFormat
                .Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(channelMask)
                .build()
        val rawMin = AudioRecord.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        check(rawMin > 0) { "Unsupported playback capture format" }
        val frameBytes = 4
        val baseSize = rawMin.coerceAtLeast(sampleRate)
        val minBuffer = ((baseSize + frameBytes - 1) / frameBytes) * frameBytes
        val capture =
            AudioRecord
                .Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuffer * 2)
                .setAudioPlaybackCaptureConfig(playbackConfig)
                .build()
        try {
            check(capture.state == AudioRecord.STATE_INITIALIZED)
            capture.startRecording()
            check(capture.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            val active = Playback(capture)
            active.thread = Thread({
                try {
                    val buffer = ByteArray(minBuffer)
                    while (active.running.get()) {
                        val count = capture.read(buffer, 0, buffer.size)
                        if (!active.running.get()) break
                        check(count > 0) { "Playback capture stopped returning audio" }
                        onPcm(buffer.copyOf(count))
                    }
                } catch (_: Exception) {
                    if (active.running.compareAndSet(true, false)) onFailure()
                }
            }, "lumina-host-audio").apply { isDaemon = true }
            active.thread.start()
            playback = active
        } catch (failure: Exception) {
            runCatching { capture.release() }
            throw failure
        }
    }

    fun stop() {
        val retired = playback ?: return
        playback = null
        retired.running.set(false)
        runCatching { retired.recorder.stop() }
        retired.thread.interrupt()
        runCatching { retired.thread.join(1_000) }
        runCatching { retired.recorder.release() }
    }
}
