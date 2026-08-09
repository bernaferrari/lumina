package com.luminaflex.ui.platform

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

object SessionRecordingExporter {
    fun exportToMp4(recordingDir: String): String? {
        val dir = File(recordingDir)
        val videoFile = File(dir, "video.lrec")
        val audioFile = File(dir, "audio.lrec")
        if (!videoFile.exists()) return null

        val framesDir = File(dir, "frames").apply { mkdirs() }
        var width = 0
        var height = 0
        var frameCount = 0

        DataInputStream(BufferedInputStream(FileInputStream(videoFile))).use { input ->
            if (input.readUTF() != "LREC1") return null
            while (input.available() > 0) {
                input.readLong()
                width = input.readInt()
                height = input.readInt()
                val stride = input.readInt()
                val size = input.readInt()
                val data = ByteArray(size)
                input.readFully(data)
                val rgba = if (stride == width * 4) {
                    data
                } else {
                    flattenStride(data, width, height, stride)
                }
                File(framesDir, "%06d.rgba".format(frameCount++)).writeBytes(rgba)
            }
        }
        if (frameCount == 0 || width <= 0 || height <= 0) return null

        val wavFile = File(dir, "audio.wav")
        if (audioFile.exists()) {
            convertAudioLrecToWav(audioFile, wavFile)
        }

        val output = File(dir, "session.mp4")
        val ffmpeg = findFfmpeg() ?: return null
        val fps = 30
        val command = buildList {
            add(ffmpeg)
            addAll(listOf("-y", "-framerate", fps.toString()))
            addAll(
                listOf(
                    "-f",
                    "rawvideo",
                    "-pix_fmt",
                    "rgba",
                    "-s",
                    "${width}x$height",
                    "-i",
                    "${framesDir.absolutePath}/%06d.rgba",
                ),
            )
            if (wavFile.exists()) {
                addAll(listOf("-i", wavFile.absolutePath, "-c:a", "aac", "-shortest"))
            }
            addAll(listOf("-c:v", "libx264", "-preset", "fast", "-pix_fmt", "yuv420p", output.absolutePath))
        }
        val process = ProcessBuilder(command)
            .redirectErrorStream(true)
            .start()
        if (process.waitFor() != 0) return null
        return if (output.exists()) output.absolutePath else null
    }

    private fun flattenStride(data: ByteArray, width: Int, height: Int, stride: Int): ByteArray {
        val out = ByteArray(width * height * 4)
        for (row in 0 until height) {
            val srcStart = row * stride
            val dstStart = row * width * 4
            System.arraycopy(data, srcStart, out, dstStart, width * 4)
        }
        return out
    }

    private fun convertAudioLrecToWav(source: File, target: File) {
        DataInputStream(BufferedInputStream(FileInputStream(source))).use { input ->
            if (input.readUTF() != "LREC1") return
            val chunks = mutableListOf<ByteArray>()
            var sampleRate = 48_000
            var channels = 2
            while (input.available() > 0) {
                input.readLong()
                sampleRate = input.readInt()
                channels = input.readInt()
                val size = input.readInt()
                val samples = ByteArray(size)
                input.readFully(samples)
                chunks += samples
            }
            if (chunks.isEmpty()) return
            val pcm = chunks.reduce { acc, bytes -> acc + bytes }
            writeWav(target, pcm, sampleRate, channels)
        }
    }

    private fun writeWav(target: File, pcm: ByteArray, sampleRate: Int, channels: Int) {
        val byteRate = sampleRate * channels * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray())
        header.putInt(36 + pcm.size)
        header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray())
        header.putInt(16)
        header.putShort(1)
        header.putShort(channels.toShort())
        header.putInt(sampleRate)
        header.putInt(byteRate)
        header.putShort((channels * 2).toShort())
        header.putShort(16)
        header.put("data".toByteArray())
        header.putInt(pcm.size)
        FileOutputStream(target).use { out ->
            out.write(header.array())
            out.write(pcm)
        }
    }

    private fun findFfmpeg(): String? {
        val path = System.getenv("PATH")?.split(File.pathSeparator).orEmpty()
        val candidates = buildList {
            add("ffmpeg")
            for (dir in path) {
                add(File(dir, "ffmpeg").absolutePath)
            }
            if (System.getProperty("os.name").contains("Mac", ignoreCase = true)) {
                add("/opt/homebrew/bin/ffmpeg")
                add("/usr/local/bin/ffmpeg")
            }
        }
        return candidates.firstOrNull { candidate ->
            runCatching {
                ProcessBuilder(candidate, "-version")
                    .redirectErrorStream(true)
                    .start()
                    .waitFor() == 0
            }.getOrDefault(false)
        }
    }
}
