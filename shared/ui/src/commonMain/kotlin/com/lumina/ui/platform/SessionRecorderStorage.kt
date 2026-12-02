package com.lumina.ui.platform

import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.PixelFormat
import com.lumina.engine.protocol.VideoFrame
import okio.BufferedSink
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer
import kotlin.random.Random
import kotlin.time.Clock

internal class SessionRecorderStorage(
    private val baseDirectory: String,
    private val maxTrackBytes: Long = MAX_TRACK_BYTES,
    private val maxFrameBytes: Long = MAX_FRAME_BYTES,
    private val encodeJpeg: ((Int, Int, ByteArray) -> ByteArray)? = null,
) {
    private val lock = SessionRecorderLock()
    private var sessionDir: String? = null
    private var videoSink: BufferedSink? = null
    private var audioSink: BufferedSink? = null
    private var videoFrameCount = 0
    private var videoBytes = 0L
    private var audioBytes = 0L
    private var failed = false
    private var sizeLimitReached = false
    private var lastVideoTimestamp = 0L
    private var lastAudioTimestamp = 0L

    fun start(sessionId: String) = lock.withLock {
        stopLocked()
        sizeLimitReached = false
        val safeId = sessionId.replace(Regex("""[^\w.-]"""), "_").take(80).ifBlank { "session" }
        // Host identity is a label, never the identity of a recording. Include time
        // for library ordering and independent randomness for concurrent recorders.
        val token = Random.nextLong().toULong().toString(16).padStart(16, '0') + Random.nextLong().toULong().toString(16).padStart(16, '0')
        val dir = "$baseDirectory/${Clock.System.now().toEpochMilliseconds()}-$token-$safeId"
        val dirPath = dir.toPath()
        FileSystem.SYSTEM.createDirectories(baseDirectory.toPath())
        FileSystem.SYSTEM.createDirectory(dirPath, mustCreate = true)
        val video = FileSystem.SYSTEM.sink(dirPath / VIDEO_PART).buffer()
        var audio: BufferedSink? = null
        try {
            audio = FileSystem.SYSTEM.sink(dirPath / AUDIO_PART).buffer()
            video.writeUtf8(if (encodeJpeg == null) LREC_MAGIC else "LREC2")
            audio.writeUtf8(LREC_MAGIC)
        } catch (e: Exception) {
            runCatching { video.close() }
            runCatching { audio?.close() }
            removeParts(dirPath)
            throw e
        }
        sessionDir = dir
        videoSink = video
        audioSink = audio
        videoFrameCount = 0
        videoBytes = 0L
        audioBytes = 0L
        lastVideoTimestamp = 0L
        lastAudioTimestamp = 0L
        failed = false
    }

    fun recordVideoFrame(frame: VideoFrame) = lock.withLock {
        val sink = videoSink ?: return@withLock
        try {
            require(frame.data.size.toLong() <= maxFrameBytes)
            require(frame.format != PixelFormat.NV12 && frame.width > 0 && frame.height > 0 && frame.timestampUs >= 0)
            val rowBytes = frame.width.toLong() * 4
            val payloadSize = rowBytes * frame.height
            require(rowBytes <= frame.stride && payloadSize in 1..maxFrameBytes)
            require((frame.height - 1L) * frame.stride + rowBytes <= frame.data.size)
            // LREC stores packed RGBA. Preserve that contract across decoder formats and row padding.
            val rgba = if (frame.format == PixelFormat.RGBA &&
                frame.stride.toLong() == rowBytes &&
                frame.data.size.toLong() == payloadSize
            ) {
                frame.data
            } else {
                ByteArray(payloadSize.toInt()).also { packed ->
                    for (row in 0 until frame.height) {
                        frame.data.copyInto(packed, row * rowBytes.toInt(), row * frame.stride, row * frame.stride + rowBytes.toInt())
                    }
                    if (frame.format == PixelFormat.BGRA) {
                        for (offset in packed.indices step 4) {
                            val blue = packed[offset]
                            packed[offset] = packed[offset + 2]
                            packed[offset + 2] = blue
                        }
                    }
                }
            }
            val payload = encodeJpeg?.invoke(frame.width, frame.height, rgba) ?: rgba
            if (!admitFrame(videoBytes, payload.size.toLong(), VIDEO_HEADER_BYTES)) return@withLock
            lastVideoTimestamp = maxOf(lastVideoTimestamp, frame.timestampUs)
            sink.writeLong(lastVideoTimestamp)
            sink.writeInt(frame.width)
            sink.writeInt(frame.height)
            sink.writeInt(rowBytes.toInt())
            sink.writeInt(payload.size)
            sink.write(payload)
            videoBytes += VIDEO_HEADER_BYTES + payload.size.toLong()
            if (sink.buffer.size >= FLUSH_INTERVAL_BYTES) sink.flush()
            if (++videoFrameCount >= MAX_RECORDING_FRAMES || videoBytes == maxTrackBytes) finishAtSizeLimit()
        } catch (e: Exception) {
            failRecording()
            throw e
        }
    }

    fun recordAudioFrame(frame: AudioFrame) = lock.withLock {
        val sink = audioSink ?: return@withLock
        val payloadSize = frame.samples.size.toLong()
        try {
            require(frame.timestampUs >= 0 && frame.sampleRate in 1..384_000 && frame.channels in 1..8)
            require(frame.samples.size % (frame.channels * 2) == 0)
            if (!admitFrame(audioBytes, payloadSize, AUDIO_HEADER_BYTES)) return@withLock
            lastAudioTimestamp = maxOf(lastAudioTimestamp, frame.timestampUs)
            sink.writeLong(lastAudioTimestamp)
            sink.writeInt(frame.sampleRate)
            sink.writeInt(frame.channels)
            sink.writeInt(frame.samples.size)
            sink.write(frame.samples)
            audioBytes += AUDIO_HEADER_BYTES + payloadSize
            if (sink.buffer.size >= FLUSH_INTERVAL_BYTES) sink.flush()
            if (audioBytes == maxTrackBytes) finishAtSizeLimit()
        } catch (e: Exception) {
            failRecording()
            throw e
        }
    }

    fun reachedSizeLimit(): Boolean = lock.withLock { sizeLimitReached }

    /**
     * Closes both track sinks and publishes the recording by renaming the
     * `.part` files to their final names. Writing under temporary names keeps a
     * crashed session from leaving a truncated `video.lrec` behind, which the
     * playback browser ([SessionRecordingLibrary]) would otherwise treat as a
     * finished recording.
     */
    fun stop(): String? = lock.withLock { stopLocked() }

    private fun stopLocked(): String? {
        val dir = sessionDir ?: return null
        val dirPath = dir.toPath()
        val closeFailure = closeSinks()
        var completed = !failed && closeFailure == null && videoBytes > 0
        try {
            if (completed) {
                publish(dirPath / AUDIO_PART, dirPath / AUDIO_FILE)
                // The library treats video.lrec as the completion marker.
                publish(dirPath / VIDEO_PART, dirPath / VIDEO_FILE)
            } else {
                // Never expose a failed/truncated recording as a finished one.
                removeParts(dirPath)
            }
        } catch (_: Exception) {
            completed = false
            removeParts(dirPath)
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

    private fun admitFrame(currentBytes: Long, payloadBytes: Long, headerBytes: Long): Boolean {
        if (failed || sizeLimitReached) return false
        if (payloadBytes !in 0..maxFrameBytes) {
            failRecording()
            return false
        }
        if (currentBytes > maxTrackBytes - headerBytes - payloadBytes) {
            finishAtSizeLimit()
            return false
        }
        return true
    }

    private fun finishAtSizeLimit() {
        sizeLimitReached = true
        if (closeSinks() != null) failed = true
    }

    private fun failRecording() {
        failed = true
        closeSinks()
    }

    private fun closeSinks(): Exception? {
        val sinks = listOfNotNull(videoSink, audioSink)
        videoSink = null
        audioSink = null
        var firstFailure: Exception? = null
        for (sink in sinks) {
            try {
                sink.close()
            } catch (e: Exception) {
                if (firstFailure == null) {
                    firstFailure = e
                } else {
                    firstFailure.addSuppressed(e)
                }
            }
        }
        return firstFailure
    }

    private fun removeParts(dir: Path) {
        runCatching { FileSystem.SYSTEM.delete(dir / VIDEO_PART, mustExist = false) }
        runCatching { FileSystem.SYSTEM.delete(dir / AUDIO_PART, mustExist = false) }
    }

    private fun publish(from: Path, to: Path) {
        val fs = FileSystem.SYSTEM
        fs.atomicMove(from, to)
    }

    private companion object {
        const val LREC_MAGIC = "LREC1"
        const val VIDEO_FILE = "video.lrec"
        const val AUDIO_FILE = "audio.lrec"
        const val VIDEO_PART = "$VIDEO_FILE.part"
        const val AUDIO_PART = "$AUDIO_FILE.part"

        // Recording is streamed to disk, but a bad decoder or peer must not
        // turn a single session into an unbounded disk write. The limits are
        // per track; reaching one completes the valid captured prefix.
        const val MAX_TRACK_BYTES = 512L * 1024 * 1024
        const val MAX_FRAME_BYTES = 64L * 1024 * 1024
        const val VIDEO_HEADER_BYTES = 24L
        const val AUDIO_HEADER_BYTES = 20L

        /** Flush streamed frames to disk once this much is pending per track. */
        const val FLUSH_INTERVAL_BYTES = 4L * 1024 * 1024
    }
}
