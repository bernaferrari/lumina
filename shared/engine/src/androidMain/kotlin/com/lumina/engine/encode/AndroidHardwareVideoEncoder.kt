package com.lumina.engine.encode

import android.media.Image
import android.media.MediaCodec
import android.os.Build
import android.os.Handler
import com.lumina.domain.model.VideoCodec
import com.lumina.engine.decode.AndroidMediaCodecSupport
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
    preferredCodec: VideoCodec = VideoCodec.H264,
) {
    val activeCodec: VideoCodec

    @Volatile
    private var codec: MediaCodec? = null

    @Volatile
    private var controlHandler: Handler? = null
    private var mimeType: String = ""

    /** Reused YUV420 scratch sized to the active frame; avoids a per-frame allocation. */
    private val yuvBuffer: ByteArray =
        ByteArray(width.coerceAtLeast(1) * height.coerceAtLeast(1) * 3 / 2)

    /**
     * Routes runtime parameter changes onto the thread that owns the codec.
     * MediaCodec is not thread-safe: encodeImage/release run on the capture
     * HandlerThread, so setParameters must not be called from the config-sync
     * thread directly.
     */
    fun attachControlHandler(handler: Handler) {
        controlHandler = handler
    }

    init {
        val (mime, resolved) = AndroidMediaCodecSupport.findEncoderMime(preferredCodec)
        mimeType = mime
        activeCodec = resolved
    }

    fun start() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && activeCodec == VideoCodec.AV1) return
        val format =
            AndroidMediaCodecSupport.createLowLatencyEncodeFormat(
                mimeType = mimeType,
                width = width,
                height = height,
                fps = fps,
                bitrateBps = bitrateBps,
            )
        codec =
            AndroidMediaCodecSupport
                .openEncoder(
                    mimeType = mimeType,
                    width = width,
                    height = height,
                    fps = fps,
                    bitrateBps = bitrateBps,
                ).apply {
                    configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    start()
                }
    }

    fun updateBitrate(bitrateBps: Int) {
        val mediaCodec = codec ?: return
        val handler = controlHandler ?: run {
            applyBitrate(mediaCodec, bitrateBps)
            return
        }
        // Serialize with encodeImage/release on the capture thread. A failed
        // post means that thread is already gone and release is imminent, so
        // the update is dropped rather than run on the wrong thread.
        handler.post { applyBitrate(mediaCodec, bitrateBps) }
    }

    private fun applyBitrate(mediaCodec: MediaCodec, bitrateBps: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            runCatching {
                val bundle =
                    android.os.Bundle().apply {
                        putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitrateBps)
                    }
                mediaCodec.setParameters(bundle)
            }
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

    fun encodeRgba(rgba: java.nio.ByteBuffer, rowStride: Int, pixelStride: Int): List<LuminaEncodedPacket> {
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
            packets +=
                LuminaEncodedPacket(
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

    private fun imageRgbaToYuv420(rgba: java.nio.ByteBuffer, rowStride: Int, pixelStride: Int, out: ByteArray) {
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

    companion object {
        /** Migrate callers from [AndroidAv1Encoder]. */
        fun create(
            width: Int,
            height: Int,
            fps: Int,
            bitrateBps: Int,
            preferredCodec: VideoCodec = VideoCodec.AV1,
        ): AndroidHardwareVideoEncoder = AndroidHardwareVideoEncoder(width, height, fps, bitrateBps, preferredCodec)
    }
}

typealias AndroidAv1Encoder = AndroidHardwareVideoEncoder
