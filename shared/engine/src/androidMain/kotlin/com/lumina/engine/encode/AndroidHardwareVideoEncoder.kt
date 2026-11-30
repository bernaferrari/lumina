package com.lumina.engine.encode

import android.graphics.ImageFormat
import android.graphics.PixelFormat
import android.media.Image
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.lumina.domain.model.VideoCodec
import com.lumina.engine.codec.openStartedCodec
import com.lumina.engine.decode.AndroidMediaCodecSupport
import uniffi.lumina_ffi.LuminaEncodedPacket

/**
 * MediaCodec encoder; [activeCodec] identifies the selected bitstream exactly.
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
    private val packetDrain: EncoderPacketDrain
    private val inputColorMatrix: EncoderInputColorMatrix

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
        packetDrain = EncoderPacketDrain(mime)
        inputColorMatrix = encoderInputColorMatrix(mime)
    }

    fun start() {
        check(codec == null) { "The Android encoder is already started" }
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q || activeCodec != VideoCodec.AV1) {
            "This Android version cannot start the selected AV1 encoder"
        }
        val format =
            AndroidMediaCodecSupport.createLowLatencyEncodeFormat(
                mimeType = mimeType,
                width = width,
                height = height,
                fps = fps,
                bitrateBps = bitrateBps,
            )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            // Match the actual limited-range input conversion. VP8's wire
            // matrix is fixed601; the other SDR codecs explicitly use709.
            format.setInteger(
                MediaFormat.KEY_COLOR_STANDARD,
                if (inputColorMatrix == EncoderInputColorMatrix.Bt601) {
                    MediaFormat.COLOR_STANDARD_BT601_NTSC
                } else {
                    MediaFormat.COLOR_STANDARD_BT709
                },
            )
            format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        }
        packetDrain.reset()
        codec = openStartedCodec(
            open = {
                AndroidMediaCodecSupport.openEncoder(
                    mimeType = mimeType,
                    width = width,
                    height = height,
                    fps = fps,
                    bitrateBps = bitrateBps,
                )
            },
            configureAndStart = {
                it.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                it.start()
            },
            releaseOnFailure = { it.release() },
        )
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

    /** Requests recovery on the codec thread; a queued request only confirms admission. */
    fun requestKeyframe(): Boolean {
        val mediaCodec = codec ?: return false
        val handler = controlHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            return handler.post { applyKeyframeRequest(mediaCodec) }
        }
        return applyKeyframeRequest(mediaCodec)
    }

    private fun applyKeyframeRequest(mediaCodec: MediaCodec): Boolean {
        if (codec !== mediaCodec) return false
        return runCatching {
            mediaCodec.setParameters(
                android.os.Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                },
            )
        }.isSuccess
    }

    private fun applyBitrate(mediaCodec: MediaCodec, bitrateBps: Int) {
        if (codec !== mediaCodec) return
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
        require(image.format == PixelFormat.RGBA_8888) { "Screen capture is not an RGBA image" }
        val crop = image.cropRect
        require(crop.width() == width && crop.height() == height) { "Screen capture dimensions changed" }
        val plane = image.planes[0]
        val source = planeForRegion(plane, crop.left, crop.top)
        return encodeRgba(
            rgba = source.buffer,
            rowStride = source.rowStride,
            pixelStride = source.pixelStride,
        )
    }

    fun encodeRgba(rgba: java.nio.ByteBuffer, rowStride: Int, pixelStride: Int): List<LuminaEncodedPacket> {
        val mediaCodec = codec ?: return emptyList()
        submitEncoderRgba(
            MediaCodecEncoderInput(mediaCodec, width, height),
            EncoderImagePlane(rgba, rowStride, pixelStride),
            width,
            height,
            android.os.SystemClock.elapsedRealtimeNanos() / 1_000,
            inputColorMatrix,
        )
        return drainPackets(mediaCodec)
    }

    fun release() {
        val active = codec
        codec = null
        runCatching { active?.stop() }
        runCatching { active?.release() }
        packetDrain.reset()
    }

    private fun drainPackets(mediaCodec: MediaCodec): List<LuminaEncodedPacket> {
        val packets = mutableListOf<LuminaEncodedPacket>()
        packetDrain.drain(MediaCodecEncoderOutput(mediaCodec)) { payload, timestampUs, keyframe ->
            packets +=
                LuminaEncodedPacket(
                    width = width.toUInt(),
                    height = height.toUInt(),
                    timestampUs = timestampUs.toULong(),
                    keyframe = keyframe,
                    payload = payload,
                )
        }
        return packets
    }

    companion object {
        /** Create an encoder using the selected codec's supported device path. */
        fun create(
            width: Int,
            height: Int,
            fps: Int,
            bitrateBps: Int,
            preferredCodec: VideoCodec = VideoCodec.AV1,
        ): AndroidHardwareVideoEncoder = AndroidHardwareVideoEncoder(width, height, fps, bitrateBps, preferredCodec)
    }
}

private class MediaCodecEncoderOutput(private val codec: MediaCodec) : EncoderOutputAccess {
    private val bufferInfo = MediaCodec.BufferInfo()

    override fun dequeue(info: EncoderOutputInfo): Int {
        val index = codec.dequeueOutputBuffer(bufferInfo, 0)
        if (index >= 0) {
            info.offset = bufferInfo.offset
            info.size = bufferInfo.size
            info.presentationTimeUs = bufferInfo.presentationTimeUs
            info.flags = bufferInfo.flags
        }
        return index
    }

    override fun buffer(index: Int) = codec.getOutputBuffer(index)

    override fun codecSpecificData(): List<java.nio.ByteBuffer> {
        val format = codec.outputFormat
        return (0..2).mapNotNull { index -> format.getByteBuffer("csd-$index") }
    }

    override fun release(index: Int) = codec.releaseOutputBuffer(index, false)
}

private class MediaCodecEncoderInput(private val codec: MediaCodec, private val width: Int, private val height: Int) : EncoderInputAccess {
    override fun dequeue() = codec.dequeueInputBuffer(2_000)
    override fun image(index: Int): EncoderYuvPlanes? {
        val image = codec.getInputImage(index) ?: return null
        require(image.format == ImageFormat.YUV_420_888) { "Encoder input is not a flexible YUV420 image" }
        val crop = image.cropRect
        require(crop.width() == width && crop.height() == height && crop.left % 2 == 0 && crop.top % 2 == 0) {
            "Encoder input image crop does not match the active frame"
        }
        val planes = image.planes
        require(planes.size == 3) { "Encoder input is not a flexible YUV420 image" }
        // queueInputBuffer returns this codec-owned Image and invalidates its
        // views; never retrieve getInputBuffer after obtaining these planes.
        return EncoderYuvPlanes(
            planeForRegion(planes[0], crop.left, crop.top),
            planeForRegion(planes[1], crop.left / 2, crop.top / 2),
            planeForRegion(planes[2], crop.left / 2, crop.top / 2),
        )
    }
    override fun queue(index: Int, size: Int, timestampUs: Long) = codec.queueInputBuffer(index, 0, size, timestampUs, 0)
}

private fun planeForRegion(plane: Image.Plane, left: Int, top: Int): EncoderImagePlane {
    require(left >= 0 && top >= 0 && plane.rowStride > 0 && plane.pixelStride > 0) { "Image plane crop is invalid" }
    val buffer = plane.buffer
    val position = buffer.position().toLong() + top.toLong() * plane.rowStride + left.toLong() * plane.pixelStride
    require(position <= buffer.limit()) { "Image plane crop is outside its buffer" }
    return EncoderImagePlane(buffer.duplicate().apply { position(position.toInt()) }, plane.rowStride, plane.pixelStride)
}
