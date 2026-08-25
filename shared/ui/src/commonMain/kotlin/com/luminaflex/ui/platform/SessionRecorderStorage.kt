package com.luminaflex.ui.platform

import com.luminaflex.engine.protocol.AudioFrame
import com.luminaflex.engine.protocol.VideoFrame
import okio.BufferedSink
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer

internal class SessionRecorderStorage(private val baseDirectory: String) {
    private var sessionDir: String? = null
    private var videoSink: BufferedSink? = null
    private var audioSink: BufferedSink? = null

    fun start(sessionId: String) {
        stop()
        val safeId = sessionId.replace(Regex("""[^\w.-]"""), "_").ifBlank { "session" }
        val dir = "$baseDirectory/$safeId"
        val dirPath = dir.toPath()
        FileSystem.SYSTEM.createDirectories(dirPath)
        val video = FileSystem.SYSTEM.sink(dirPath / VIDEO_PART).buffer()
        val audio = try {
            FileSystem.SYSTEM.sink(dirPath / AUDIO_PART).buffer()
        } catch (e: Exception) {
            video.close()
            throw e
        }
        video.writeUtf8(LREC_MAGIC)
        audio.writeUtf8(LREC_MAGIC)
        sessionDir = dir
        videoSink = video
        audioSink = audio
    }

    fun recordVideoFrame(frame: VideoFrame) {
        val sink = videoSink ?: return
        sink.writeLong(frame.timestampUs)
        sink.writeInt(frame.width)
        sink.writeInt(frame.height)
        sink.writeInt(frame.stride)
        sink.writeInt(frame.data.size)
        sink.write(frame.data)
        if (sink.buffer.size >= FLUSH_INTERVAL_BYTES) sink.flush()
    }

    fun recordAudioFrame(frame: AudioFrame) {
        val sink = audioSink ?: return
        sink.writeLong(frame.timestampUs)
        sink.writeInt(frame.sampleRate)
        sink.writeInt(frame.channels)
        sink.writeInt(frame.samples.size)
        sink.write(frame.samples)
        if (sink.buffer.size >= FLUSH_INTERVAL_BYTES) sink.flush()
    }

    /**
     * Closes both track sinks and publishes the recording by renaming the
     * `.part` files to their final names. Writing under temporary names keeps a
     * crashed session from leaving a truncated `video.lrec` behind, which the
     * playback browser ([SessionRecordingLibrary]) would otherwise treat as a
     * finished recording.
     */
    fun stop(): String? {
        val dir = sessionDir ?: return null
        val dirPath = dir.toPath()
        try {
            videoSink?.close()
            audioSink?.close()
            publish(dirPath / VIDEO_PART, dirPath / VIDEO_FILE)
            publish(dirPath / AUDIO_PART, dirPath / AUDIO_FILE)
        } finally {
            videoSink = null
            audioSink = null
            sessionDir = null
        }
        return dir
    }

    private fun publish(from: Path, to: Path) {
        val fs = FileSystem.SYSTEM
        if (fs.exists(from)) fs.atomicMove(from, to)
    }

    private companion object {
        const val LREC_MAGIC = "LREC1"
        const val VIDEO_FILE = "video.lrec"
        const val AUDIO_FILE = "audio.lrec"
        const val VIDEO_PART = "$VIDEO_FILE.part"
        const val AUDIO_PART = "$AUDIO_FILE.part"

        /** Flush streamed frames to disk once this much is pending per track. */
        const val FLUSH_INTERVAL_BYTES = 4L * 1024 * 1024
    }
}
