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

    fun readAudioPcm(recordingDir: String): ByteArray? {
        val audioPath = "$recordingDir/audio.lrec".toPath()
        if (!FileSystem.SYSTEM.exists(audioPath)) return null
        val bytes = FileSystem.SYSTEM.read(audioPath) { readByteArray() }
        val buffer = Buffer().write(bytes)
        if (buffer.readUtf8() != "LREC1") return null
        val chunks = mutableListOf<ByteArray>()
        while (!buffer.exhausted()) {
            buffer.readLong()
            buffer.readInt()
            buffer.readInt()
            val size = buffer.readInt()
            chunks += buffer.readByteArray(size.toLong())
        }
        if (chunks.isEmpty()) return null
        return chunks.reduce { acc, chunk -> acc + chunk }
    }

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