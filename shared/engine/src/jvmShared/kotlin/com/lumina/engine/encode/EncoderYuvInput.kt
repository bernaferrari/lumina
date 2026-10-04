package com.lumina.engine.encode

import java.nio.ByteBuffer

internal data class EncoderImagePlane(val buffer: ByteBuffer, val rowStride: Int, val pixelStride: Int)
internal data class EncoderYuvPlanes(val y: EncoderImagePlane, val u: EncoderImagePlane, val v: EncoderImagePlane)
internal enum class EncoderInputColorMatrix { Bt601, Bt709 }

internal fun encoderInputColorMatrix(mimeType: String) =
    if (mimeType == "video/x-vnd.on2.vp8") EncoderInputColorMatrix.Bt601 else EncoderInputColorMatrix.Bt709

internal interface EncoderInputAccess {
    fun dequeue(): Int
    fun image(index: Int): EncoderYuvPlanes?
    fun queue(index: Int, size: Int, timestampUs: Long)
}

/** The input ownership boundary used by MediaCodec and plain JVM fixtures. */
internal fun submitEncoderRgba(
    input: EncoderInputAccess,
    source: EncoderImagePlane,
    width: Int,
    height: Int,
    timestampUs: Long,
    matrix: EncoderInputColorMatrix = EncoderInputColorMatrix.Bt709,
): Boolean {
    require(width > 0 && height > 0 && width % 2 == 0 && height % 2 == 0) {
        "Encoder YUV420 dimensions must be positive and even"
    }
    val pixels = width.toLong() * height
    require(pixels <= Int.MAX_VALUE * 2L / 3) { "Encoder input dimensions are too large" }
    val byteCount = pixels * 3 / 2
    require(timestampUs >= 0) { "Encoder input timestamp is negative" }
    val index = input.dequeue()
    if (index < 0) return false
    try {
        val target = checkNotNull(input.image(index)) { "Encoder input image is unavailable" }
        validatePlane(source, width, height, sampleBytes = 4, writable = false)
        validatePlane(target.y, width, height, sampleBytes = 1, writable = true)
        validatePlane(target.u, width / 2, height / 2, sampleBytes = 1, writable = true)
        validatePlane(target.v, width / 2, height / 2, sampleBytes = 1, writable = true)
        writeRgbaImage(source, target, width, height, matrix)
        input.queue(index, byteCount.toInt(), timestampUs)
        return true
    } catch (failure: Throwable) {
        // MediaCodec has no cancelInputBuffer. Return an empty buffer before
        // the owner retires the failed encoder, preserving the original error.
        try {
            input.queue(index, 0, timestampUs)
        } catch (cleanupFailure: Throwable) {
            if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
        }
        throw failure
    }
}

private fun validatePlane(plane: EncoderImagePlane, width: Int, height: Int, sampleBytes: Int, writable: Boolean) {
    require(plane.rowStride > 0 && plane.pixelStride >= sampleBytes) { "Encoder image plane has invalid strides" }
    val rowBytes = (width - 1L) * plane.pixelStride + sampleBytes
    require(rowBytes <= plane.rowStride) { "Encoder image plane rows overlap" }
    val end = plane.buffer.position().toLong() + (height - 1L) * plane.rowStride + rowBytes
    require(end <= plane.buffer.limit()) { "Encoder image plane is truncated" }
    require(!writable || !plane.buffer.isReadOnly) { "Encoder input image is read-only" }
}

private fun writeRgbaImage(source: EncoderImagePlane, target: EncoderYuvPlanes, width: Int, height: Int, matrix: EncoderInputColorMatrix) {
    val coefficients = if (matrix == EncoderInputColorMatrix.Bt601) BT601 else BT709
    val sourceStart = source.buffer.position()
    val yStart = target.y.buffer.position()
    val uStart = target.u.buffer.position()
    val vStart = target.v.buffer.position()
    for (row in 0 until height step 2) {
        for (column in 0 until width step 2) {
            var red = 0
            var green = 0
            var blue = 0
            for (dy in 0..1) {
                val sourceRow = sourceStart + (row + dy) * source.rowStride
                val yRow = yStart + (row + dy) * target.y.rowStride
                for (dx in 0..1) {
                    val offset = sourceRow + (column + dx) * source.pixelStride
                    val r = source.buffer.get(offset).toInt() and 255
                    val g = source.buffer.get(offset + 1).toInt() and 255
                    val b = source.buffer.get(offset + 2).toInt() and 255
                    red += r
                    green += g
                    blue += b
                    val y = ((coefficients.yr * r + coefficients.yg * g + coefficients.yb * b + 32_768) shr 16) + 16
                    target.y.buffer.put(yRow + (column + dx) * target.y.pixelStride, y.coerceIn(16, 235).toByte())
                }
            }
            // Average each 2x2 block rather than dropping three chroma samples.
            val r = (red + 2) / 4
            val g = (green + 2) / 4
            val b = (blue + 2) / 4
            val u = ((coefficients.ur * r + coefficients.ug * g + coefficients.ub * b + 32_768) shr 16) + 128
            val v = ((coefficients.vr * r + coefficients.vg * g + coefficients.vb * b + 32_768) shr 16) + 128
            target.u.buffer.put(
                uStart + row / 2 * target.u.rowStride + column / 2 * target.u.pixelStride,
                u.coerceIn(16, 240).toByte(),
            )
            target.v.buffer.put(
                vStart + row / 2 * target.v.rowStride + column / 2 * target.v.pixelStride,
                v.coerceIn(16, 240).toByte(),
            )
        }
    }
}

private class YuvCoefficients(
    val yr: Int,
    val yg: Int,
    val yb: Int,
    val ur: Int,
    val ug: Int,
    val ub: Int,
    val vr: Int,
    val vg: Int,
    val vb: Int,
)

// 16-bit limited-range ITU coefficients, matching the actual SDR wire profile.
private val BT601 = YuvCoefficients(16_829, 33_039, 6_416, -9_714, -19_071, 28_785, 28_785, -24_103, -4_682)
private val BT709 = YuvCoefficients(11_966, 40_254, 4_064, -6_596, -22_189, 28_785, 28_785, -26_145, -2_640)
