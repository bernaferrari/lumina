package com.lumina.ui.platform

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

object SessionRecordingExporter {
    fun exportToMp4(recordingDir: String): String? {
        val dir = File(recordingDir)
        if (!File(dir, "video.lrec").isFile) return null
        var work: File? = null
        var process: Process? = null
        try {
            val temporary = java.nio.file.Files.createTempDirectory(dir.toPath(), ".export-").toFile()
            work = temporary
            // The bounded header index limits temporary file count as well as
            // memory. PAM stores each decoded RGBA frame without another codec.
            val frames = SessionRecordingLrecReader.indexVideoFrames(recordingDir) ?: return null
            val first = frames.first()
            val timeline = File(temporary, "video.ffconcat")
            var previousTimestamp = -1L
            timeline.bufferedWriter().use { manifest ->
                manifest.appendLine("ffconcat version 1.0")
                frames.forEachIndexed { index, header ->
                    val frame = checkNotNull(SessionRecordingLrecReader.readIndexedVideoFrame(recordingDir, header))
                    require(frame.width == first.width && frame.height == first.height) { "Recording resolution changed" }
                    // Older captures may contain equal timestamps. Keep every
                    // frame while giving the encoder strictly increasing PTS.
                    val timestamp = (frame.timestampUs - first.timestampUs).coerceAtLeast(Math.addExact(previousTimestamp, 1))
                    if (index > 0) manifest.appendLine("duration ${seconds(timestamp - previousTimestamp)}")
                    previousTimestamp = timestamp
                    val image = File(temporary, "frame-$index.pam")
                    image.outputStream().buffered().use { output ->
                        output.write(
                            "P7\nWIDTH ${frame.width}\nHEIGHT ${frame.height}\nDEPTH 4\nMAXVAL 255\nTUPLTYPE RGB_ALPHA\nENDHDR\n"
                                .toByteArray(Charsets.US_ASCII),
                        )
                        output.write(frame.rgba)
                    }
                    // Generated relative names contain no user-controlled path
                    // text. A microsecond demux timebase avoids 25fps rounding.
                    manifest.appendLine("file ${image.name}")
                    manifest.appendLine("option framerate 1000000")
                }
                manifest.appendLine("duration 0.033333")
            }
            val wav = File(temporary, "audio.wav")
            writeWav(wav, recordingDir, first.timestampUs)
            val ffmpeg = findFfmpeg() ?: return null
            val output = File(temporary, "session.mp4")
            val command = buildList {
                add(ffmpeg)
                addAll(listOf("-nostdin", "-y", "-f", "concat", "-safe", "0", "-i", timeline.absolutePath))
                if (wav.exists()) addAll(listOf("-i", wav.absolutePath, "-c:a", "aac"))
                addAll(listOf("-vf", "pad=ceil(iw/2)*2:ceil(ih/2)*2", "-c:v", "libx264", "-preset", "fast"))
                // The input rate describes timestamp precision, not playback
                // speed. Keep nominal H.264 rate sane and preserve exact PTS.
                addAll(listOf("-x264-params", "fps=30/1", "-bf", "0", "-fps_mode", "vfr"))
                addAll(listOf("-enc_time_base", "1:1000000", "-video_track_timescale", "1000000"))
                // With no B-frames, MP4 derives preceding sample durations from
                // adjacent PTS; the final frame needs an explicit visible hold.
                addAll(listOf("-bsf:v", "setts=duration=33333"))
                addAll(listOf("-pix_fmt", "yuv420p", "-movflags", "+faststart", output.absolutePath))
            }
            process = ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectOutput(File(temporary, "ffmpeg.log"))
                .start()
            if (!process.waitFor(120, java.util.concurrent.TimeUnit.SECONDS) || process.exitValue() != 0) return null
            if (!output.isFile || output.length() == 0L) return null
            val destination = File(dir, "session.mp4")
            java.nio.file.Files.move(output.toPath(), destination.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            return destination.absolutePath
        } catch (cancelled: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        } catch (_: Exception) {
            return null
        } finally {
            process?.let { if (it.isAlive) it.destroyForcibly() }
            work?.deleteRecursively()
        }
    }

    private fun seconds(microseconds: Long): String =
        "${microseconds / 1_000_000}.${(microseconds % 1_000_000).toString().padStart(6, '0')}"

    /** Stream PCM onto the video timeline, including late audio starts and interrupted audio. */
    private fun writeWav(target: File, recordingDir: String, videoStartUs: Long) {
        if (!File(recordingDir, "audio.lrec").isFile) return
        var byteCount = 0L
        var sampleRate = 0
        var channels = 0
        RandomAccessFile(target, "rw").use { output ->
            output.write(ByteArray(44))
            val silence = ByteArray(8192)
            val valid = SessionRecordingLrecReader.forEachAudioFrame(recordingDir) { frame ->
                sampleRate = frame.sampleRate
                channels = frame.channels
                val alignment = channels * 2
                val bytesPerSecond = sampleRate.toLong() * alignment
                val elapsed = frame.timestampUs - videoStartUs
                // Bound disk use before multiplying potentially untrusted timestamps.
                val magnitude = if (elapsed < 0) -elapsed else elapsed
                require(magnitude / 1_000_000 <= (512L * 1024 * 1024) / bytesPerSecond)
                val offset = (magnitude / 1_000_000 * sampleRate + magnitude % 1_000_000 * sampleRate / 1_000_000) * alignment
                val intendedStart = if (elapsed < 0) -offset else offset
                while (byteCount < intendedStart) {
                    val size = minOf(intendedStart - byteCount, silence.size.toLong()).toInt()
                    output.write(silence, 0, size)
                    byteCount += size
                }
                val skip = (byteCount - intendedStart).coerceIn(0, frame.pcm.size.toLong()).toInt()
                val size = frame.pcm.size - skip
                require(byteCount + size <= 512L * 1024 * 1024)
                output.write(frame.pcm, skip, size)
                byteCount += size
            }
            require(valid) { "Recording audio is invalid" }
            if (byteCount > 0) {
                val byteRate = sampleRate * channels * 2
                val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                header.put("RIFF".toByteArray()).putInt(36 + byteCount.toInt()).put("WAVE".toByteArray())
                header.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(channels.toShort())
                header.putInt(sampleRate).putInt(byteRate).putShort((channels * 2).toShort()).putShort(16)
                header.put("data".toByteArray()).putInt(byteCount.toInt())
                output.seek(0)
                output.write(header.array())
            }
        }
        if (byteCount == 0L) target.delete()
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
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start()
                    .let { probe ->
                        try {
                            probe.waitFor(5, java.util.concurrent.TimeUnit.SECONDS) && probe.exitValue() == 0
                        } finally {
                            if (probe.isAlive) probe.destroyForcibly()
                        }
                    }
            }.getOrDefault(false)
        }
    }
}
