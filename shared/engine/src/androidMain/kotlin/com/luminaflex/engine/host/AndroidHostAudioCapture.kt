package com.luminaflex.engine.host

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import java.util.concurrent.atomic.AtomicBoolean

class AndroidHostAudioCapture {
    private var recorder: AudioRecord? = null
    private var thread: Thread? = null
    private val running = AtomicBoolean(false)

    fun start(projection: MediaProjection, onPcm: (ByteArray) -> Unit) {
        stop()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return
        }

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
        val minBuffer =
            AudioRecord
                .getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
                .coerceAtLeast(sampleRate)
        val capture =
            AudioRecord
                .Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuffer * 2)
                .setAudioPlaybackCaptureConfig(playbackConfig)
                .build()
        recorder = capture
        running.set(true)
        capture.startRecording()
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
                name = "lumina-host-audio"
                isDaemon = true
                start()
            }
    }

    fun stop() {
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
