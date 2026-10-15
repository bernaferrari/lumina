package com.lumina.ui.platform

import android.graphics.ImageFormat
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.util.concurrent.TimeUnit

/** Feed one decoded frame at a time; no full-recording pixel list or NV21 layout guess. */
actual fun exportSessionRecording(recordingDir: String): String? {
    val frames = SessionRecordingLrecReader.indexVideoFrames(recordingDir) ?: return null
    val first = frames.first()
    val width = (first.width + 1) and -2
    val height = (first.height + 1) and -2
    val output = runCatching { File.createTempFile(".export-", ".mp4", File(recordingDir)) }.getOrNull() ?: return null
    var codec: MediaCodec? = null
    var muxer: MediaMuxer? = null
    var codecStarted = false
    var muxerStarted = false
    var success = false
    try {
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec = encoder
        encoder.configure(
            MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            },
            null,
            null,
            MediaCodec.CONFIGURE_FLAG_ENCODE,
        )
        val writer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxer = writer
        encoder.start()
        codecStarted = true
        val info = MediaCodec.BufferInfo()
        var track = -1
        var eos = false
        fun drain(waitForEos: Boolean = false) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            do {
                when (val index = encoder.dequeueOutputBuffer(info, 10_000)) {
                    MediaCodec.INFO_TRY_AGAIN_LATER -> if (!waitForEos) return
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        check(!muxerStarted)
                        track = writer.addTrack(encoder.outputFormat)
                        writer.start()
                        muxerStarted = true
                    }
                    else -> if (index >= 0) {
                        try {
                            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                check(muxerStarted)
                                val bytes = checkNotNull(encoder.getOutputBuffer(index))
                                bytes.position(info.offset)
                                bytes.limit(info.offset + info.size)
                                writer.writeSampleData(track, bytes, info)
                            }
                            eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        } finally {
                            encoder.releaseOutputBuffer(index, false)
                        }
                    }
                }
                check(System.nanoTime() < deadline) { "Video encoder timed out" }
            } while (!eos)
        }
        fun inputIndex(): Int {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline) {
                val index = encoder.dequeueInputBuffer(10_000)
                if (index >= 0) return index
                drain()
            }
            error("Video encoder input timed out")
        }
        var lastTimestamp = 0L
        frames.forEachIndexed { index, header ->
            val frame = checkNotNull(SessionRecordingLrecReader.readIndexedVideoFrame(recordingDir, header))
            val input = inputIndex()
            val image = checkNotNull(encoder.getInputImage(input)) { "Encoder has no flexible YUV input image" }
            image.use { writeYuv(frame, image) }
            val timestamp = (frame.timestampUs - first.timestampUs).coerceAtLeast(if (index == 0) 0 else lastTimestamp + 1)
            require(timestamp <= Long.MAX_VALUE - 33_333)
            encoder.queueInputBuffer(input, 0, width * height * 3 / 2, timestamp, 0)
            lastTimestamp = timestamp
            drain()
        }
        encoder.queueInputBuffer(inputIndex(), 0, 0, lastTimestamp + 33_333, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        drain(waitForEos = true)
        check(eos && muxerStarted)
        encoder.stop()
        codecStarted = false
        writer.stop()
        muxerStarted = false
        val destination = File(recordingDir, "session.mp4")
        java.nio.file.Files.move(output.toPath(), destination.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        success = true
        return destination.absolutePath
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return null
    } finally {
        if (codecStarted) runCatching { codec?.stop() }
        runCatching { codec?.release() }
        if (muxerStarted) runCatching { muxer?.stop() }
        runCatching { muxer?.release() }
        if (!success) output.delete()
    }
}

/** Respect each encoder plane's row/pixel strides; flexible YUV is not necessarily NV21. */
private fun writeYuv(frame: LrecTimedVideoFrame, image: Image) {
    require(image.format == ImageFormat.YUV_420_888 && image.planes.size == 3)
    val crop = image.cropRect
    require(crop.left == 0 && crop.top == 0 && crop.width() > 0 && crop.height() > 0)
    val yPlane = image.planes[0]
    val uPlane = image.planes[1]
    val vPlane = image.planes[2]
    val yBase = yPlane.buffer.position()
    val uBase = uPlane.buffer.position()
    val vBase = vPlane.buffer.position()
    val columns = IntArray(crop.width()) { x -> (x.toLong() * frame.width / crop.width()).toInt() * 4 }
    for (y in 0 until crop.height()) {
        val row = (y.toLong() * frame.height / crop.height()).toInt() * frame.width * 4
        for (x in 0 until crop.width()) {
            val pixel = row + columns[x]
            val r = frame.rgba[pixel].toInt() and 255
            val g = frame.rgba[pixel + 1].toInt() and 255
            val b = frame.rgba[pixel + 2].toInt() and 255
            val luma = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).coerceIn(0, 255)
            yPlane.buffer.put(yBase + y * yPlane.rowStride + x * yPlane.pixelStride, luma.toByte())
            if (x % 2 == 0 && y % 2 == 0) {
                val u = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).coerceIn(0, 255)
                val v = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).coerceIn(0, 255)
                uPlane.buffer.put(uBase + y / 2 * uPlane.rowStride + x / 2 * uPlane.pixelStride, u.toByte())
                vPlane.buffer.put(vBase + y / 2 * vPlane.rowStride + x / 2 * vPlane.pixelStride, v.toByte())
            }
        }
    }
}
