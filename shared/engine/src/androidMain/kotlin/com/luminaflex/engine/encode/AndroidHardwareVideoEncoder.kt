package com.luminaflex.engine.encode

import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import com.luminaflex.domain.model.VideoCodec
import uniffi.lumina_ffi.LuminaEncodedPacket

/**
 * Hardware encoder — AV1 primary, VP9 fallback when AV1 HW is unavailable.
 * Rust rav1e remains the desktop path; mobile uses MediaCodec only.
 */
class AndroidHardwareVideoEncoder(
    private val width: Int,
    private val height: Int,
    private val fps: Int = 60,
    private val bitrateBps: Int = 12_000_000,
    preferredCodec: VideoCodec = VideoCodec.AV1,
) {
    val activeCodec: VideoCodec
    private var codec: MediaCodec? = null
    private val mimeType: String
    private val yuvBuffer = ByteArray(width * height * 3 / 2)

    init {
        val (mime, resolved) = resolveCodec(preferredCodec)
        mimeType = mime
        activeCodec = resolved
    }

    fun start() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && activeCodec == VideoCodec.AV1) return
        val format = MediaFormat.createVideoFormat(mimeType, width, height).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
            )
            setInteger(MediaFormat.KEY_PRIORITY, 0)
        }
        codec = MediaCodec.createEncoderByType(mimeType).apply {
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
    }

    fun updateBitrate(bitrateBps: Int) {
        val mediaCodec = codec ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            val bundle = android.os.Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitrateBps)
            }
            mediaCodec.setParameters(bundle)
        }
    }

    fun encodeImage(image: Image): List<LuminaEncodedPacket> {
        val plane = image.planes[0]
        return encodeRgba(
            rgba = plane.buffer,
            rowStride = plane.rowStride,
            pixelStride = plane.pixelStride,
        )
    }

    fun encodeBlackFrame(): List<LuminaEncodedPacket> {
        fillBlackYuv420(yuvBuffer)
        return encodeYuv(yuvBuffer)
    }

    fun encodeRgba(
        rgba: java.nio.ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
    ): List<LuminaEncodedPacket> {
        if (codec == null) return emptyList()
        imageRgbaToYuv420(rgba, rowStride, pixelStride, yuvBuffer)
        return encodeYuv(yuvBuffer)
    }

    fun release() {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
    }

    private fun encodeYuv(yuv: ByteArray): List<LuminaEncodedPacket> {
        val mediaCodec = codec ?: return emptyList()
        val inputIndex = mediaCodec.dequeueInputBuffer(2_000)
        if (inputIndex < 0) return drainPackets(mediaCodec)

        val buffer = mediaCodec.getInputBuffer(inputIndex) ?: return drainPackets(mediaCodec)
        buffer.clear()
        buffer.put(yuv)
        val timestampUs = android.os.SystemClock.elapsedRealtimeNanos() / 1_000
        mediaCodec.queueInputBuffer(inputIndex, 0, yuv.size, timestampUs, 0)
        return drainPackets(mediaCodec)
    }

    private fun drainPackets(mediaCodec: MediaCodec): List<LuminaEncodedPacket> {
        val packets = mutableListOf<LuminaEncodedPacket>()
        val bufferInfo = MediaCodec.BufferInfo()
        while (true) {
            val outputIndex = mediaCodec.dequeueOutputBuffer(bufferInfo, 0)
            if (outputIndex < 0) break
            val outputBuffer = mediaCodec.getOutputBuffer(outputIndex) ?: continue
            val payload = ByteArray(bufferInfo.size)
            outputBuffer.get(payload)
            packets += LuminaEncodedPacket(
                width = width.toUInt(),
                height = height.toUInt(),
                timestampUs = bufferInfo.presentationTimeUs.toULong(),
                keyframe = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0,
                payload = payload,
            )
            mediaCodec.releaseOutputBuffer(outputIndex, false)
        }
        return packets
    }

    private fun fillBlackYuv420(out: ByteArray) {
        val ySize = width * height
        for (index in 0 until ySize) {
            out[index] = 16.toByte()
        }
        for (index in ySize until out.size) {
            out[index] = 128.toByte()
        }
    }

    private fun imageRgbaToYuv420(
        rgba: java.nio.ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        out: ByteArray,
    ) {
        var yIndex = 0
        var uvIndex = width * height
        for (row in 0 until height) {
            val rowStart = row * rowStride
            for (col in 0 until width) {
                val offset = rowStart + col * pixelStride
                val r = rgba.get(offset).toInt() and 0xFF
                val g = rgba.get(offset + 1).toInt() and 0xFF
                val b = rgba.get(offset + 2).toInt() and 0xFF
                val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                out[yIndex++] = y.coerceIn(0, 255).toByte()
                if (row % 2 == 0 && col % 2 == 0) {
                    val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    out[uvIndex++] = v.coerceIn(0, 255).toByte()
                    out[uvIndex++] = u.coerceIn(0, 255).toByte()
                }
            }
        }
    }

    private fun resolveCodec(preferred: VideoCodec): Pair<String, VideoCodec> {
        val candidates = when (preferred) {
            VideoCodec.AV1 -> listOf(VideoCodec.AV1, VideoCodec.VP9)
            VideoCodec.VP9 -> listOf(VideoCodec.VP9, VideoCodec.AV1)
            else -> listOf(VideoCodec.AV1, VideoCodec.VP9)
        }
        for (candidate in candidates) {
            val mime = mimeFor(candidate) ?: continue
            if (isEncoderAvailable(mime)) {
                return mime to candidate
            }
        }
        return MediaFormat.MIMETYPE_VIDEO_VP9 to VideoCodec.VP9
    }

    private fun mimeFor(codec: VideoCodec): String? = when (codec) {
        VideoCodec.AV1 -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaFormat.MIMETYPE_VIDEO_AV1
        } else {
            null
        }
        VideoCodec.VP9 -> MediaFormat.MIMETYPE_VIDEO_VP9
        else -> null
    }

    private fun isEncoderAvailable(mime: String): Boolean =
        runCatching {
            val codecInfo = MediaCodec.createEncoderByType(mime)
            codecInfo.release()
            true
        }.getOrDefault(false)

    companion object {
        /** Migrate callers from [AndroidAv1Encoder]. */
        fun create(
            width: Int,
            height: Int,
            fps: Int,
            bitrateBps: Int,
            preferredCodec: VideoCodec = VideoCodec.AV1,
        ): AndroidHardwareVideoEncoder =
            AndroidHardwareVideoEncoder(width, height, fps, bitrateBps, preferredCodec)
    }
}

typealias AndroidAv1Encoder = AndroidHardwareVideoEncoder