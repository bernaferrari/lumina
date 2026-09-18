package com.luminaflex.ui.platform

import com.luminaflex.engine.protocol.AudioFrame
import com.luminaflex.engine.protocol.VideoFrame
import okio.BufferedSink
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer

internal class SessionRecorderStorage(
    private val baseDirectory: String,
    private val maxTrackBytes: Long = MAX_TRACK_BYTES,
    private val maxFrameBytes: Long = MAX_FRAME_BYTES,
) {
    private var sessionDir: String? = null
    private var videoSink: BufferedSink? = null
    private var audioSink: BufferedSink? = null
    private var videoBytes = 0L
    private var audioBytes = 0L
    private var failed = false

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
        videoBytes = 0L
        audioBytes = 0L
        failed = false
    }

    fun recordVideoFrame(frame: VideoFrame) {
        val sink = videoSink ?: return
        val payloadSize = frame.data.size.toLong()
        if (!canAppend(videoBytes, payloadSize, VIDEO_HEADER_BYTES)) {
            failRecording()
            return
        }
        sink.writeLong(frame.timestampUs)
        sink.writeInt(frame.width)
        sink.writeInt(frame.height)
        sink.writeInt(frame.stride)
        sink.writeInt(frame.data.size)
        sink.write(frame.data)
        videoBytes += VIDEO_HEADER_BYTES + payloadSize
        if (sink.buffer.size >= FLUSH_INTERVAL_BYTES) sink.flush()
    }

    fun recordAudioFrame(frame: AudioFrame) {
        val sink = audioSink ?: return
        val payloadSize = frame.samples.size.toLong()
        if (!canAppend(audioBytes, payloadSize, AUDIO_HEADER_BYTES)) {
            failRecording()
            return
        }
        sink.writeLong(frame.timestampUs)
        sink.writeInt(frame.sampleRate)
        sink.writeInt(frame.channels)
        sink.writeInt(frame.samples.size)
        sink.write(frame.samples)
        audioBytes += AUDIO_HEADER_BYTES + payloadSize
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
        val completed = !failed
        try {
            videoSink?.close()
            audioSink?.close()
            if (completed) {
                publish(dirPath / VIDEO_PART, dirPath / VIDEO_FILE)
                publish(dirPath / AUDIO_PART, dirPath / AUDIO_FILE)
            } else {
                // Never expose a failed/truncated recording as a finished one.
                FileSystem.SYSTEM.delete(dirPath / VIDEO_PART, mustExist = false)
                FileSystem.SYSTEM.delete(dirPath / AUDIO_PART, mustExist = false)
            }
        } finally {
            videoSink = null
            audioSink = null
            sessionDir = null
            videoBytes = 0L
            audioBytes = 0L
            failed = false
        }
        return dir.takeIf { completed }
    }

    private fun canAppend(currentBytes: Long, payloadBytes: Long, headerBytes: Long): Boolean {
        return !failed &&
            payloadBytes in 0..maxFrameBytes &&
            currentBytes <= maxTrackBytes - headerBytes - payloadBytes
    }

    private fun failRecording() {
        failed = true
        runCatching { videoSink?.flush() }
        runCatching { audioSink?.flush() }
        runCatching { videoSink?.close() }
        runCatching { audioSink?.close() }
        videoSink = null
        audioSink = null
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

        // Recording is streamed to disk, but a bad decoder or peer must not
        // turn a single session into an unbounded disk write. The limits are
        // deliberately generous for normal sessions and are per track.
        const val MAX_TRACK_BYTES = 512L * 1024 * 1024
        const val MAX_FRAME_BYTES = 64L * 1024 * 1024
        const val VIDEO_HEADER_BYTES = 24L
        const val AUDIO_HEADER_BYTES = 20L

        /** Flush streamed frames to disk once this much is pending per track. */
        const val FLUSH_INTERVAL_BYTES = 4L * 1024 * 1024
    }
}
