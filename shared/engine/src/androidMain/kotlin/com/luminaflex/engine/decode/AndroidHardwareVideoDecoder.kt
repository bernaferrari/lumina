package com.luminaflex.engine.decode

import android.graphics.ImageFormat
import android.media.Image
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import com.luminaflex.domain.model.VideoCodec
import com.luminaflex.engine.rust.RustVideoFrame


class AndroidHardwareVideoDecoder(
    preferredCodec: VideoCodec = VideoCodec.AV1,
) : PlatformVideoDecoder {
    private var codec: MediaCodec? = null
    private var configuredWidth = 0
    private var configuredHeight = 0
    private val mimeType: String = resolveDecoderMime(preferredCodec)
    private var rgbaScratch: ByteArray? = null

    override fun decode(packet: EncodedVideoPacket): RustVideoFrame? {
        if (mimeType == MediaFormat.MIMETYPE_VIDEO_AV1 && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return null
        }
        ensureCodec(packet.width, packet.height)
        val mediaCodec = codec ?: return null

        val inputIndex = mediaCodec.dequeueInputBuffer(TIMEOUT_US)
        if (inputIndex >= 0) {
            val inputBuffer = mediaCodec.getInputBuffer(inputIndex) ?: return null
            inputBuffer.clear()
            val payload = packet.payload
            if (payload.size > inputBuffer.capacity()) return null
            inputBuffer.put(payload)
            val flags = if (packet.keyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            mediaCodec.queueInputBuffer(
                inputIndex,
                0,
                payload.size,
                packet.timestampUs,
                flags,
            )
        }

        val bufferInfo = MediaCodec.BufferInfo()
        val outputIndex = mediaCodec.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
        if (outputIndex < 0) return null

        return try {
            val image = mediaCodec.getOutputImage(outputIndex)
            image?.toRgbaFrame(
                width = packet.width,
                height = packet.height,
                timestampUs = packet.timestampUs,
            )
        } finally {
            mediaCodec.releaseOutputBuffer(outputIndex, false)
        }
    }

    override fun release() {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        configuredWidth = 0
        configuredHeight = 0
        rgbaScratch = null
    }

    private fun ensureCodec(width: Int, height: Int) {
        if (codec != null && configuredWidth == width && configuredHeight == height) return
        release()
        val format = MediaFormat.createVideoFormat(mimeType, width, height)
        codec = MediaCodec.createDecoderByType(mimeType).apply {
            configure(format, null, null, 0)
            start()
        }
        configuredWidth = width
        configuredHeight = height
    }

    private fun resolveDecoderMime(preferred: VideoCodec): String {
        val candidates = when (preferred) {
            VideoCodec.VP8 -> listOf(
                MediaFormat.MIMETYPE_VIDEO_VP8,
                MediaFormat.MIMETYPE_VIDEO_VP9,
                MediaFormat.MIMETYPE_VIDEO_AV1,
            )
            VideoCodec.VP9 -> listOf(
                MediaFormat.MIMETYPE_VIDEO_VP9,
                MediaFormat.MIMETYPE_VIDEO_AV1,
                MediaFormat.MIMETYPE_VIDEO_VP8,
            )
            else -> listOf(
                MediaFormat.MIMETYPE_VIDEO_AV1,
                MediaFormat.MIMETYPE_VIDEO_VP9,
                MediaFormat.MIMETYPE_VIDEO_VP8,
            )
        }
        return candidates.firstOrNull { isDecoderAvailable(it) }
            ?: MediaFormat.MIMETYPE_VIDEO_VP9
    }

    private fun isDecoderAvailable(mime: String): Boolean =
        runCatching {
            val info = MediaCodec.createDecoderByType(mime)
            info.release()
            true
        }.getOrDefault(false)

    private fun Image.toRgbaFrame(width: Int, height: Int, timestampUs: Long): RustVideoFrame? {
        if (format != ImageFormat.YUV_420_888) return null
        val needed = width * height * 4
        val rgba = rgbaScratch?.takeIf { it.size == needed } ?: ByteArray(needed).also { rgbaScratch = it }
        val planes = planes
        val yBuffer = planes[0].buffer
        val uBuffer = planes[1].buffer
        val vBuffer = planes[2].buffer
        val yRowStride = planes[0].rowStride
        val uvRowStride = planes[1].rowStride
        val uvPixelStride = planes[1].pixelStride

        var rgbaOffset = 0
        for (row in 0 until height) {
            for (col in 0 until width) {
                val yIndex = row * yRowStride + col
                val uvIndex = (row / 2) * uvRowStride + (col / 2) * uvPixelStride
                val y = (yBuffer.get(yIndex).toInt() and 0xFF) - 16
                val u = (uBuffer.get(uvIndex).toInt() and 0xFF) - 128
                val v = (vBuffer.get(uvIndex).toInt() and 0xFF) - 128
                val r = clamp((298 * y + 409 * v + 128) shr 8)
                val g = clamp((298 * y - 100 * u - 208 * v + 128) shr 8)
                val b = clamp((298 * y + 516 * u + 128) shr 8)
                rgba[rgbaOffset++] = r.toByte()
                rgba[rgbaOffset++] = g.toByte()
                rgba[rgbaOffset++] = b.toByte()
                rgba[rgbaOffset++] = 0xFF.toByte()
            }
        }
        return RustVideoFrame(
            width = width,
            height = height,
            timestampUs = timestampUs,
            data = rgba.copyOf(),
            stride = width * 4,
        )
    }

    private fun clamp(value: Int): Int = value.coerceIn(0, 255)

    private companion object {
        const val TIMEOUT_US = 10_000L
    }
}

typealias AndroidAv1Decoder = AndroidHardwareVideoDecoder