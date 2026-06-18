package com.luminaflex.ui.platform

import com.luminaflex.engine.protocol.AudioFrame
import com.luminaflex.engine.protocol.VideoFrame
import okio.Buffer
import okio.FileSystem
import okio.Path.Companion.toPath

internal class SessionRecorderStorage(
    private val baseDirectory: String,
) {
    private var sessionDir: String? = null
    private var videoBuffer: Buffer? = null
    private var audioBuffer: Buffer? = null

    fun start(sessionId: String) {
        stop()
        val safeId = sessionId.replace(Regex("""[^\w.-]"""), "_").ifBlank { "session" }
        val dir = "$baseDirectory/$safeId"
        FileSystem.SYSTEM.createDirectories(dir.toPath())
        sessionDir = dir
        videoBuffer = Buffer().apply { writeUtf8("LREC1") }
        audioBuffer = Buffer().apply { writeUtf8("LREC1") }
    }

    fun recordVideoFrame(frame: VideoFrame) {
        val buffer = videoBuffer ?: return
        buffer.writeLong(frame.timestampUs)
        buffer.writeInt(frame.width)
        buffer.writeInt(frame.height)
        buffer.writeInt(frame.stride)
        buffer.writeInt(frame.data.size)
        buffer.write(frame.data)
    }

    fun recordAudioFrame(frame: AudioFrame) {
        val buffer = audioBuffer ?: return
        buffer.writeLong(frame.timestampUs)
        buffer.writeInt(frame.sampleRate)
        buffer.writeInt(frame.channels)
        buffer.writeInt(frame.samples.size)
        buffer.write(frame.samples)
    }

    fun stop(): String? {
        val dir = sessionDir ?: return null
        val dirPath = dir.toPath()
        videoBuffer?.let { buffer ->
            FileSystem.SYSTEM.write(dirPath / "video.lrec") { write(buffer.readByteArray()) }
        }
        audioBuffer?.let { buffer ->
            FileSystem.SYSTEM.write(dirPath / "audio.lrec") { write(buffer.readByteArray()) }
        }
        videoBuffer = null
        audioBuffer = null
        sessionDir = null
        return dir
    }
}