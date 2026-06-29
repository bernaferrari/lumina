package com.luminaflex.ui.platform

import okio.Buffer
import okio.FileSystem
import okio.Path.Companion.toPath

internal data class LrecVideoFrame(
    val width: Int,
    val height: Int,
    val stride: Int,
    val rgba: ByteArray,
)

/**
 * A decoded LREC video frame with its original capture timestamp (microseconds).
 * Used by [SessionRecordingPlayer] to drive the timeline and playback cadence.
 */
internal data class LrecTimedVideoFrame(
    val timestampUs: Long,
    val width: Int,
    val height: Int,
    val rgba: ByteArray,
)

internal data class LrecAudio(
    val pcm: ByteArray,
    val sampleRate: Int,
    val channels: Int,
)

internal object SessionRecordingLrecReader {
    fun readVideoFrames(recordingDir: String): List<LrecVideoFrame>? {
        val videoPath = "$recordingDir/video.lrec".toPath()
        if (!FileSystem.SYSTEM.exists(videoPath)) return null
        val bytes = FileSystem.SYSTEM.read(videoPath) { readByteArray() }
        val buffer = Buffer().write(bytes)
        if (buffer.readUtf8() != "LREC1") return null
        val frames = mutableListOf<LrecVideoFrame>()
        while (!buffer.exhausted()) {
            buffer.readLong()
            val width = buffer.readInt()
            val height = buffer.readInt()
            val stride = buffer.readInt()
            val size = buffer.readInt()
            val data = buffer.readByteArray(size.toLong())
            val rgba = if (stride == width * 4) {
                data
            } else {
                flattenStride(data, width, height, stride)
            }
            frames += LrecVideoFrame(width, height, stride, rgba)
        }
        return frames.takeIf { it.isNotEmpty() }
    }

    /**
     * Reads every video frame together with its capture timestamp. Unlike
     * [readVideoFrames] (which drops timing for the export path), this preserves
     * the per-frame [LrecTimedVideoFrame.timestampUs] so playback can compute a
     * true timeline, duration, and FPS-scaled cadence. Returns `null` when the
     * recording is missing, malformed, or empty.
     */
    fun readTimedVideoFrames(recordingDir: String): List<LrecTimedVideoFrame>? {
        val videoPath = "$recordingDir/video.lrec".toPath()
        if (!FileSystem.SYSTEM.exists(videoPath)) return null
        val bytes = FileSystem.SYSTEM.read(videoPath) { readByteArray() }
        val buffer = Buffer().write(bytes)
        if (buffer.readUtf8() != "LREC1") return null
        val frames = mutableListOf<LrecTimedVideoFrame>()
        while (!buffer.exhausted()) {
            val timestampUs = buffer.readLong()
            val width = buffer.readInt()
            val height = buffer.readInt()
            val stride = buffer.readInt()
            val size = buffer.readInt()
            val data = buffer.readByteArray(size.toLong())
            val rgba = if (stride == width * 4) data else flattenStride(data, width, height, stride)
            frames += LrecTimedVideoFrame(timestampUs, width, height, rgba)
        }
        return frames.takeIf { it.isNotEmpty() }
    }

    fun readAudio(recordingDir: String): LrecAudio? {
        val audioPath = "$recordingDir/audio.lrec".toPath()
        if (!FileSystem.SYSTEM.exists(audioPath)) return null
        val bytes = FileSystem.SYSTEM.read(audioPath) { readByteArray() }
        val buffer = Buffer().write(bytes)
        if (buffer.readUtf8() != "LREC1") return null
        val chunks = mutableListOf<ByteArray>()
        var sampleRate = 48_000
        var channels = 2
        while (!buffer.exhausted()) {
            buffer.readLong()
            sampleRate = buffer.readInt()
            channels = buffer.readInt()
            val size = buffer.readInt()
            chunks += buffer.readByteArray(size.toLong())
        }
        if (chunks.isEmpty()) return null
        return LrecAudio(
            pcm = chunks.reduce { acc, chunk -> acc + chunk },
            sampleRate = sampleRate,
            channels = channels.coerceIn(1, 2),
        )
    }

    fun readAudioPcm(recordingDir: String): ByteArray? = readAudio(recordingDir)?.pcm

    private fun flattenStride(data: ByteArray, width: Int, height: Int, stride: Int): ByteArray {
        val out = ByteArray(width * height * 4)
        for (row in 0 until height) {
            val srcStart = row * stride
            val dstStart = row * width * 4
            data.copyInto(out, dstStart, srcStart, srcStart + width * 4)
        }
        return out
    }
}