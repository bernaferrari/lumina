package com.lumina.engine.decode

import android.graphics.ImageFormat
import android.media.Image
import android.media.MediaCodec
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.lumina.engine.rust.RustVideoFrame
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Dedicated-thread MediaCodec decoder with low-latency format keys.
 * Surface output avoids RGBA readback; buffer output is only for emergency fallback.
 */
internal class LowLatencyMediaCodecDecoder(private val mimeType: String, private val renderToSurface: Boolean) {
    private val codecThread = HandlerThread("LuminaMediaCodec").apply { start() }
    private val codecHandler = Handler(codecThread.looper)

    @Volatile
    private var codec: MediaCodec? = null

    @Volatile
    private var outputSurface: Surface? = null

    @Volatile
    private var configuredWidth = 0

    @Volatile
    private var configuredHeight = 0

    @Volatile
    private var released = false

    private var rgbaScratch: ByteArray? = null
    private val pendingInput = AtomicReference<EncodedVideoPacket?>(null)

    fun attachOutputSurface(surface: Surface) {
        runOnCodecThread {
            // Re-attaching the same surface must not recreate the codec: the
            // presentation layer re-attaches on recomposition, and every
            // release/recreate drops in-flight frames.
            if (outputSurface === surface) return@runOnCodecThread
            outputSurface = surface
            releaseCodecLocked()
        }
    }

    fun detachOutputSurface() {
        runOnCodecThread {
            outputSurface = null
            releaseCodecLocked()
        }
    }

    fun decode(packet: EncodedVideoPacket): RustVideoFrame? {
        if (released) return null
        if (renderToSurface && outputSurface == null) return null

        val result = AtomicReference<RustVideoFrame?>(null)
        val latch = CountDownLatch(1)
        codecHandler.post {
            if (released) {
                latch.countDown()
                return@post
            }
            result.set(decodeOnCodecThread(packet))
            latch.countDown()
        }
        latch.await(DECODE_WAIT_MS, TimeUnit.MILLISECONDS)
        return result.get()
    }

    fun release() {
        released = true
        val latch = CountDownLatch(1)
        codecHandler.post {
            releaseCodecLocked()
            latch.countDown()
        }
        latch.await(500, TimeUnit.MILLISECONDS)
        codecThread.quitSafely()
    }

    private fun decodeOnCodecThread(packet: EncodedVideoPacket): RustVideoFrame? {
        ensureCodecLocked(packet.width, packet.height)
        val mediaCodec = codec ?: return null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            drainLateOutputBuffers(mediaCodec, drop = true)
        }

        val inputIndex = mediaCodec.dequeueInputBuffer(INPUT_TIMEOUT_US)
        if (inputIndex >= 0) {
            val inputBuffer = mediaCodec.getInputBuffer(inputIndex) ?: return drainOutputLocked(mediaCodec)
            val payload = packet.payload
            if (payload.size > inputBuffer.capacity()) {
                return drainOutputLocked(mediaCodec)
            }
            inputBuffer.clear()
            inputBuffer.put(payload)
            val flags = if (packet.keyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            mediaCodec.queueInputBuffer(
                inputIndex,
                0,
                payload.size,
                packet.timestampUs,
                flags,
            )
        } else {
            pendingInput.set(packet)
        }

        return drainOutputLocked(mediaCodec, packet)
    }

    private fun drainOutputLocked(mediaCodec: MediaCodec, packet: EncodedVideoPacket? = null): RustVideoFrame? {
        val bufferInfo = MediaCodec.BufferInfo()
        var renderedFrame: RustVideoFrame? = null

        while (true) {
            val outputIndex = mediaCodec.dequeueOutputBuffer(bufferInfo, OUTPUT_TIMEOUT_US)
            when {
                outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> continue
                outputIndex < 0 -> continue
                else -> {
                    val shouldRender = bufferInfo.size > 0
                    if (renderToSurface && outputSurface != null) {
                        mediaCodec.releaseOutputBuffer(outputIndex, shouldRender)
                        if (shouldRender && packet != null) {
                            renderedFrame =
                                RustVideoFrame(
                                    width = packet.width,
                                    height = packet.height,
                                    timestampUs = packet.timestampUs,
                                    data = ByteArray(0),
                                    stride = 0,
                                )
                        }
                    } else {
                        renderedFrame = try {
                            mediaCodec.getOutputImage(outputIndex)?.toRgbaFrame(
                                width = configuredWidth,
                                height = configuredHeight,
                                timestampUs = bufferInfo.presentationTimeUs,
                            )
                        } finally {
                            mediaCodec.releaseOutputBuffer(outputIndex, false)
                        } ?: renderedFrame
                    }
                }
            }
        }

        pendingInput.getAndSet(null)?.let { queued ->
            val inputIndex = mediaCodec.dequeueInputBuffer(0)
            if (inputIndex >= 0) {
                val inputBuffer = mediaCodec.getInputBuffer(inputIndex) ?: return renderedFrame
                val payload = queued.payload
                if (payload.size <= inputBuffer.capacity()) {
                    inputBuffer.clear()
                    inputBuffer.put(payload)
                    val flags = if (queued.keyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    mediaCodec.queueInputBuffer(
                        inputIndex,
                        0,
                        payload.size,
                        queued.timestampUs,
                        flags,
                    )
                }
            }
        }

        return renderedFrame
    }

    private fun drainLateOutputBuffers(mediaCodec: MediaCodec, drop: Boolean) {
        val bufferInfo = MediaCodec.BufferInfo()
        while (true) {
            val outputIndex = mediaCodec.dequeueOutputBuffer(bufferInfo, 0)
            if (outputIndex < 0) break
            if (renderToSurface && outputSurface != null) {
                mediaCodec.releaseOutputBuffer(outputIndex, !drop && bufferInfo.size > 0)
            } else {
                mediaCodec.releaseOutputBuffer(outputIndex, false)
            }
        }
    }

    private fun ensureCodecLocked(width: Int, height: Int) {
        val surface = if (renderToSurface) outputSurface else null
        if (codec != null && configuredWidth == width && configuredHeight == height) {
            if (!renderToSurface || surface != null) return
        }
        releaseCodecLocked()

        val format = AndroidMediaCodecSupport.createLowLatencyDecodeFormat(mimeType, width, height)
        val created =
            runCatching {
                AndroidMediaCodecSupport.openDecoder(mimeType, width, height).apply {
                    configure(format, surface, null, 0)
                    start()
                }
            }.getOrNull() ?: return

        codec = created
        configuredWidth = width
        configuredHeight = height
    }

    private fun releaseCodecLocked() {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        configuredWidth = 0
        configuredHeight = 0
        pendingInput.set(null)
    }

    private fun runOnCodecThread(block: () -> Unit) {
        val latch = CountDownLatch(1)
        codecHandler.post {
            block()
            latch.countDown()
        }
        latch.await(500, TimeUnit.MILLISECONDS)
    }

    private fun Image.toRgbaFrame(width: Int, height: Int, timestampUs: Long): RustVideoFrame? {
        if (format != ImageFormat.YUV_420_888) return null
        val needed = width * height * 4
        // Grow-only scratch: a resolution drop must not force a realloc when
        // the stream flips back up again.
        val rgba = rgbaScratch?.takeIf { it.size >= needed } ?: ByteArray(needed).also { rgbaScratch = it }
        val planes = planes
        val yBuffer = planes[0].buffer
        val uBuffer = planes[1].buffer
        val vBuffer = planes[2].buffer
        val yRowStride = planes[0].rowStride
        val uvRowStride = planes[1].rowStride
        val uvPixelStride = planes[1].pixelStride

        // Row-wise conversion: hoisted row bases and a per-pair chroma
        // advance instead of per-pixel division/multiplication.
        var rgbaOffset = 0
        var yRowBase = 0
        var uvRowBase = 0
        for (row in 0 until height) {
            var chroma = uvRowBase
            var half = 0
            for (col in 0 until width) {
                val y = (yBuffer.get(yRowBase + col).toInt() and 0xFF) - 16
                val u = (uBuffer.get(chroma).toInt() and 0xFF) - 128
                val v = (vBuffer.get(chroma).toInt() and 0xFF) - 128
                val r = clamp((298 * y + 409 * v + 128) shr 8)
                val g = clamp((298 * y - 100 * u - 208 * v + 128) shr 8)
                val b = clamp((298 * y + 516 * u + 128) shr 8)
                rgba[rgbaOffset++] = r.toByte()
                rgba[rgbaOffset++] = g.toByte()
                rgba[rgbaOffset++] = b.toByte()
                rgba[rgbaOffset++] = 0xFF.toByte()
                if (++half == 2) {
                    half = 0
                    chroma += uvPixelStride
                }
            }
            yRowBase += yRowStride
            if (row and 1 == 1) uvRowBase += uvRowStride
        }
        // Downstream holds frames past the next decode (SharedFlow emission
        // plus async compose rendering), so the handed-off buffer must be
        // owned: exactly one copy here, never an alias of the scratch.
        return RustVideoFrame(
            width = width,
            height = height,
            timestampUs = timestampUs,
            data = rgba.copyOf(needed),
            stride = width * 4,
        )
    }

    private fun clamp(value: Int): Int = value.coerceIn(0, 255)

    private companion object {
        const val INPUT_TIMEOUT_US = 2_000L
        const val OUTPUT_TIMEOUT_US = 3_000L
        const val DECODE_WAIT_MS = 20L
    }
}
