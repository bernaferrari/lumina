package com.lumina.engine.decode

import android.graphics.ImageFormat
import android.media.Image
import android.media.MediaCodec
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.lumina.engine.codec.openStartedCodec
import com.lumina.engine.rust.RustVideoFrame
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Dedicated codec worker with bounded reference-chain admission and owned surfaces. */
internal class LowLatencyMediaCodecDecoder(
    private val mimeType: String,
    private val renderToSurface: Boolean,
    private val onPresentedFrame: (RustVideoFrame) -> Unit = {},
    private val onRecoveryNeeded: () -> Unit = {},
) {
    private val codecThread = HandlerThread("LuminaMediaCodec").apply { start() }
    private val codecHandler = Handler(codecThread.looper)
    private val mailbox = DecoderPacketMailbox(renderToSurface)
    private val retired = CountDownLatch(1)
    private val recoveryLock = Any()
    private var lastRecoveryRequestMs = Long.MIN_VALUE
    private var codec: MediaCodec? = null
    private var codecEpoch = 0L
    private var outputSurface: Surface? = null
    private var configuredWidth = 0
    private var configuredHeight = 0
    private var rgbaScratch: ByteArray? = null
    private var outputDrainDeadlineMs = 0L
    private var retryWork: DecoderPacketMailbox.Work? = null
    private var retryStartedMs = 0L
    private val codecWake = Runnable { runCodecWake() }

    val hasOutputSurface: Boolean get() = mailbox.hasSurface

    fun retainBootstrapKeyframe(packet: EncodedVideoPacket) {
        admit(mailbox.offer(packet))
    }

    fun attachOutputSurface(surface: Surface) {
        admit(mailbox.attach(surface))
    }

    fun detachOutputSurface() {
        admit(mailbox.attach(null))
    }

    fun decode(packet: EncodedVideoPacket): RustVideoFrame? {
        val admission = mailbox.offer(packet)
        admit(admission)
        val work = admission.work ?: return null
        // Surface rendering already reports presentation asynchronously. Waiting
        // per packet only moves the native FIFO into the Android Handler queue.
        if (renderToSurface) return null
        val frame = work.await(DECODE_WAIT_MS)
        if (!work.isCompleted) {
            work.finish()
            admit(mailbox.invalidate(work))
        }
        return frame
    }

    fun release() {
        admit(mailbox.retire())
        // A late codec call retains its cleanup worker. The worker quits its own
        // looper after retiring the exact codec; a caller timeout cannot lose it.
        if (Thread.currentThread() !== codecThread) retired.await(RELEASE_WAIT_MS, TimeUnit.MILLISECONDS)
    }

    private fun admit(admission: DecoderPacketMailbox.Admission) {
        if (admission.schedule) codecHandler.post(codecWake)
        if (admission.recover) requestRecovery()
    }

    private fun requestRecovery() {
        val now = android.os.SystemClock.uptimeMillis()
        val request = synchronized(recoveryLock) {
            if (lastRecoveryRequestMs != Long.MIN_VALUE && now - lastRecoveryRequestMs < RECOVERY_INTERVAL_MS) {
                false
            } else {
                lastRecoveryRequestMs = now
                true
            }
        }
        if (request) runCatching { onRecoveryNeeded() }
    }

    private fun runCodecWake() {
        var continueDraining = false
        var work: DecoderPacketMailbox.Work? = null
        var processed = 0
        try {
            while (true) {
                if (processed++ == MAX_WORK_PER_WAKE) break
                val snapshot = mailbox.take()
                if (codecEpoch != snapshot.epoch) {
                    releaseCodecLocked()
                    codecEpoch = snapshot.epoch
                    outputSurface = snapshot.surface as Surface?
                }
                if (snapshot.retired) {
                    releaseCodecLocked()
                    retired.countDown()
                    codecThread.quitSafely()
                    return
                }
                work = snapshot.work
                if (work == null) {
                    codec?.let { drainOutputLocked(it) }
                    continueDraining = renderToSurface &&
                        codec != null &&
                        android.os.SystemClock.uptimeMillis() < outputDrainDeadlineMs
                    break
                }
                if (!mailbox.isCurrent(work.epoch, snapshot.surface)) {
                    work.finish()
                    continue
                }
                ensureCodecLocked(work.packet.width, work.packet.height, snapshot.epoch, snapshot.surface)
                val active = codec
                if (active == null) {
                    work.finish()
                    admit(mailbox.invalidate(work.epoch))
                    continue
                }
                // Output frames may be coalesced; encoded reference packets may
                // only be discarded together with their dependent chain.
                drainOutputLocked(active)
                val inputIndex = active.dequeueInputBuffer(INPUT_TIMEOUT_US)
                if (inputIndex < 0) {
                    val now = android.os.SystemClock.uptimeMillis()
                    if (retryWork !== work) {
                        retryWork = work
                        retryStartedMs = now
                    }
                    if (now - retryStartedMs >= INPUT_RETRY_DEADLINE_MS) {
                        work.finish()
                        admit(mailbox.invalidate(work.epoch))
                    } else {
                        admit(mailbox.retry(work))
                        continueDraining = true
                        break
                    }
                    continue
                }
                retryWork = null
                // Any failure after dequeuing retires this codec. This returns
                // the owned index even when no input ByteBuffer is available.
                val input = checkNotNull(active.getInputBuffer(inputIndex))
                check(work.packet.payload.size <= input.capacity()) { "Encoded picture exceeds decoder input capacity" }
                input.clear()
                input.put(work.packet.payload)
                active.queueInputBuffer(
                    inputIndex,
                    0,
                    work.packet.payload.size,
                    work.packet.timestampUs,
                    if (work.packet.keyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0,
                )
                outputDrainDeadlineMs = android.os.SystemClock.uptimeMillis() + OUTPUT_DRAIN_MS
                val frame = drainOutputLocked(active)
                work.finish(if (mailbox.isCurrent(work.epoch, snapshot.surface)) frame else null)
            }
        } catch (_: Exception) {
            work?.finish()
            val failedEpoch = codecEpoch
            releaseCodecLocked()
            admit(mailbox.invalidate(failedEpoch))
        } finally {
            if (mailbox.finishWake(continueDraining)) codecHandler.postDelayed(codecWake, DRAIN_INTERVAL_MS)
        }
    }

    private fun ensureCodecLocked(width: Int, height: Int, epoch: Long, surfaceIdentity: Any?) {
        if (codec != null && configuredWidth == width && configuredHeight == height) return
        releaseCodecLocked()
        codecEpoch = epoch
        outputSurface = surfaceIdentity as Surface?
        val format = AndroidMediaCodecSupport.createLowLatencyDecodeFormat(mimeType, width, height)
        val created = openStartedCodec(
            open = { AndroidMediaCodecSupport.openDecoder(mimeType, width, height) },
            configureAndStart = { active ->
                active.configure(format, outputSurface, null, 0)
                active.start()
                if (renderToSurface) {
                    active.setOnFrameRenderedListener({ source, timestampUs, _ ->
                        try {
                            mailbox.publishIfCurrent(epoch, surfaceIdentity) {
                                if (codec === source) {
                                    onPresentedFrame(RustVideoFrame(width, height, timestampUs, ByteArray(0), 0))
                                }
                            }
                        } catch (_: Exception) {
                            admit(mailbox.invalidate(epoch))
                        }
                    }, codecHandler)
                }
            },
            releaseOnFailure = { it.release() },
        )
        codec = created
        configuredWidth = width
        configuredHeight = height
    }

    private fun drainOutputLocked(active: MediaCodec): RustVideoFrame? {
        val info = MediaCodec.BufferInfo()
        var latest: RustVideoFrame? = null
        repeat(MAX_OUTPUTS_PER_DRAIN) {
            val index = active.dequeueOutputBuffer(info, OUTPUT_TIMEOUT_US)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return latest
                index < 0 -> return@repeat
                else -> {
                    val pictureFlags = MediaCodec.BUFFER_FLAG_END_OF_STREAM or MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                    val picture = info.flags and pictureFlags == 0 && (renderToSurface || info.size > 0)
                    if (renderToSurface) {
                        active.releaseOutputBuffer(index, picture && mailbox.isCurrent(codecEpoch, outputSurface))
                    } else {
                        try {
                            if (picture && mailbox.isCurrent(codecEpoch, outputSurface)) {
                                active.getOutputImage(index)?.let { image ->
                                    try {
                                        latest = image.toRgbaFrame(configuredWidth, configuredHeight, info.presentationTimeUs) ?: latest
                                    } finally {
                                        image.close()
                                    }
                                }
                            }
                        } finally {
                            active.releaseOutputBuffer(index, false)
                        }
                    }
                }
            }
        }
        return latest
    }

    private fun releaseCodecLocked() {
        val previous = codec
        codec = null
        retryWork = null
        outputDrainDeadlineMs = 0
        configuredWidth = 0
        configuredHeight = 0
        runCatching { previous?.stop() }
        runCatching { previous?.release() }
    }

    private fun Image.toRgbaFrame(width: Int, height: Int, timestampUs: Long): RustVideoFrame? {
        if (format != ImageFormat.YUV_420_888) return null
        if (width <= 0 || height <= 0) return null
        val imagePlanes = planes
        if (imagePlanes.size < 3) return null

        val cropLeft = cropRect.left.coerceIn(0, this.width)
        val cropTop = cropRect.top.coerceIn(0, this.height)
        val outWidth = cropRect.width().coerceIn(0, this.width - cropLeft)
        val outHeight = cropRect.height().coerceIn(0, this.height - cropTop)
        if (outWidth <= 0 || outHeight <= 0) return null
        val neededLong = outWidth.toLong() * outHeight.toLong() * 4L
        if (neededLong <= 0L || neededLong > Int.MAX_VALUE) return null
        val needed = neededLong.toInt()

        val yPlane = imagePlanes[0]
        val uPlane = imagePlanes[1]
        val vPlane = imagePlanes[2]
        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        val uRowStride = uPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vRowStride = vPlane.rowStride
        val vPixelStride = vPlane.pixelStride
        if (yRowStride <= 0 || yPixelStride <= 0 || uRowStride <= 0 || uPixelStride <= 0 || vRowStride <= 0 || vPixelStride <= 0) {
            return null
        }

        val lastSourceX = cropLeft + outWidth - 1
        val lastSourceY = cropTop + outHeight - 1
        fun lastIndex(position: Int, rowStride: Int, pixelStride: Int, sourceX: Int, sourceY: Int): Long =
            position.toLong() + sourceY.toLong() * rowStride + sourceX.toLong() * pixelStride
        val yLast = lastIndex(yBuffer.position(), yRowStride, yPixelStride, lastSourceX, lastSourceY)
        val uLast = lastIndex(uBuffer.position(), uRowStride, uPixelStride, lastSourceX / 2, lastSourceY / 2)
        val vLast = lastIndex(vBuffer.position(), vRowStride, vPixelStride, lastSourceX / 2, lastSourceY / 2)
        if (yLast >= yBuffer.limit() || uLast >= uBuffer.limit() || vLast >= vBuffer.limit()) return null

        // Grow-only scratch: a resolution drop must not force a realloc when
        // the stream flips back up again.
        val rgba = rgbaScratch?.takeIf { it.size >= needed } ?: ByteArray(needed).also { rgbaScratch = it }
        val yPosition = yBuffer.position()
        val uPosition = uBuffer.position()
        val vPosition = vBuffer.position()
        var rgbaOffset = 0
        for (row in 0 until outHeight) {
            val sourceY = cropTop + row
            val yRowBase = yPosition.toLong() + sourceY.toLong() * yRowStride
            val chromaRow = sourceY / 2
            val uRowBase = uPosition.toLong() + chromaRow.toLong() * uRowStride
            val vRowBase = vPosition.toLong() + chromaRow.toLong() * vRowStride
            for (col in 0 until outWidth) {
                val sourceX = cropLeft + col
                val chromaCol = sourceX / 2
                val yIndex = yRowBase + sourceX.toLong() * yPixelStride
                val uIndex = uRowBase + chromaCol.toLong() * uPixelStride
                val vIndex = vRowBase + chromaCol.toLong() * vPixelStride
                val y = (yBuffer.get(yIndex.toInt()).toInt() and 0xFF) - 16
                val u = (uBuffer.get(uIndex.toInt()).toInt() and 0xFF) - 128
                val v = (vBuffer.get(vIndex.toInt()).toInt() and 0xFF) - 128
                val r = clamp((298 * y + 409 * v + 128) shr 8)
                val g = clamp((298 * y - 100 * u - 208 * v + 128) shr 8)
                val b = clamp((298 * y + 516 * u + 128) shr 8)
                rgba[rgbaOffset++] = r.toByte()
                rgba[rgbaOffset++] = g.toByte()
                rgba[rgbaOffset++] = b.toByte()
                rgba[rgbaOffset++] = 0xFF.toByte()
            }
        }
        // Downstream holds frames past the next decode (SharedFlow emission
        // plus async compose rendering), so the handed-off buffer must be
        // owned: exactly one copy here, never an alias of the scratch.
        return RustVideoFrame(
            width = outWidth,
            height = outHeight,
            timestampUs = timestampUs,
            data = rgba.copyOf(needed),
            stride = outWidth * 4,
        )
    }

    private fun clamp(value: Int): Int = value.coerceIn(0, 255)

    private companion object {
        const val INPUT_TIMEOUT_US = 2_000L
        const val OUTPUT_TIMEOUT_US = 0L
        const val DECODE_WAIT_MS = 500L
        const val RELEASE_WAIT_MS = 500L
        const val INPUT_RETRY_DEADLINE_MS = 100L
        const val OUTPUT_DRAIN_MS = 100L
        const val DRAIN_INTERVAL_MS = 3L
        const val RECOVERY_INTERVAL_MS = 500L
        const val MAX_WORK_PER_WAKE = 4
        const val MAX_OUTPUTS_PER_DRAIN = 32
    }
}
