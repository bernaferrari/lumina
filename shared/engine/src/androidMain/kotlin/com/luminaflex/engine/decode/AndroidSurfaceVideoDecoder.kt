package com.luminaflex.engine.decode

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import com.luminaflex.domain.model.VideoCodec
import com.luminaflex.engine.rust.RustVideoFrame

/**
 * Hardware decode to [Surface] for zero-copy presentation (Android SurfaceView path).
 * Falls back to [AndroidHardwareVideoDecoder] when no surface is attached.
 */
class AndroidSurfaceVideoDecoder(
    preferredCodec: VideoCodec = VideoCodec.AV1,
) : PlatformVideoDecoder {
    private var surface: Surface? = null
    private val fallback = AndroidHardwareVideoDecoder(preferredCodec)
    private var surfaceCodec: MediaCodec? = null
    private var configuredWidth = 0
    private var configuredHeight = 0
    private val mimeType: String = resolveSurfaceMime(preferredCodec)

    fun attachSurface(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        releaseSurfaceCodec()
        surfaceTexture.setDefaultBufferSize(width.coerceAtLeast(1), height.coerceAtLeast(1))
        surface = Surface(surfaceTexture)
        configuredWidth = 0
        configuredHeight = 0
    }

    fun detachSurface() {
        releaseSurfaceCodec()
        surface?.release()
        surface = null
    }

    override fun decode(packet: EncodedVideoPacket): RustVideoFrame? {
        val targetSurface = surface
        if (targetSurface == null) {
            return fallback.decode(packet)
        }
        ensureSurfaceCodec(packet.width, packet.height, targetSurface)
        val codec = surfaceCodec ?: return fallback.decode(packet)

        val inputIndex = codec.dequeueInputBuffer(TIMEOUT_US)
        if (inputIndex >= 0) {
            val inputBuffer = codec.getInputBuffer(inputIndex) ?: return null
            inputBuffer.clear()
            val payload = packet.payload
            if (payload.size > inputBuffer.capacity()) return null
            inputBuffer.put(payload)
            val flags = if (packet.keyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            codec.queueInputBuffer(inputIndex, 0, payload.size, packet.timestampUs, flags)
        }

        val bufferInfo = MediaCodec.BufferInfo()
        val outputIndex = codec.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
        if (outputIndex < 0) return null
        val render = bufferInfo.size > 0
        codec.releaseOutputBuffer(outputIndex, render)
        if (!render) return null
        return RustVideoFrame(
            width = packet.width,
            height = packet.height,
            timestampUs = packet.timestampUs,
            data = ByteArray(0),
            stride = 0,
        )
    }

    val rendersToSurface: Boolean
        get() = surface != null

    override fun release() {
        detachSurface()
        fallback.release()
    }

    private fun ensureSurfaceCodec(width: Int, height: Int, outputSurface: Surface) {
        if (surfaceCodec != null && configuredWidth == width && configuredHeight == height) return
        releaseSurfaceCodec()
        if (mimeType == MediaFormat.MIMETYPE_VIDEO_AV1 && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return
        }
        if (!isDecoderAvailable(mimeType)) {
            return
        }
        val format = MediaFormat.createVideoFormat(mimeType, width, height)
        surfaceCodec = MediaCodec.createDecoderByType(mimeType).apply {
            configure(format, outputSurface, null, 0)
            start()
        }
        configuredWidth = width
        configuredHeight = height
    }

    private fun releaseSurfaceCodec() {
        runCatching { surfaceCodec?.stop() }
        runCatching { surfaceCodec?.release() }
        surfaceCodec = null
        configuredWidth = 0
        configuredHeight = 0
    }

    private fun resolveSurfaceMime(preferred: VideoCodec): String {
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

    private companion object {
        const val TIMEOUT_US = 8_000L
    }
}