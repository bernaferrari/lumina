package com.lumina.engine.encode

import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class EncoderYuvInputTest {
    @Test fun flexiblePlanarImageRespectsPaddingAndDisjointChromaPlanes() {
        val output = PlanarInput()
        val rgba = ByteBuffer.wrap(
            ByteArray(8 * 4).apply {
                for (offset in indices step 4) {
                    this[offset] = 255.toByte()
                    this[offset + 3] = 255.toByte()
                }
            },
        )
        assertEquals(true, submitEncoderRgba(output, EncoderImagePlane(rgba, 16, 4), 4, 2, 123))
        assertContentEquals(byteArrayOf(63, 63, 63, 63), output.backing.copyOfRange(1, 5))
        assertContentEquals(
            byteArrayOf(63, 63, 63, 63),
            output.backing.copyOfRange(7, 11),
            "the second Y row starts at its reported rowStride",
        )
        assertContentEquals(byteArrayOf(102, 102), output.backing.copyOfRange(16, 18))
        assertContentEquals(byteArrayOf(240.toByte(), 240.toByte()), output.backing.copyOfRange(20, 22))
        val written = (1..4).toSet() + (7..10).toSet() + setOf(16, 17, 20, 21)
        for (index in output.backing.indices.filterNot { it in written }) assertEquals(77.toByte(), output.backing[index])
        assertEquals(listOf(Triple(7, 12, 123L)), output.queued)
        assertEquals(
            listOf(1, 16, 20),
            output.planes.let {
                listOf(it.y.buffer.position(), it.u.buffer.position(), it.v.buffer.position())
            },
        )
    }

    @Test fun interleavedChromaAndPaddedRgbaRowsUseEachReportedPixelStride() {
        val rgba = ByteBuffer.wrap(ByteArray(97) { 77 }).apply { position(3) }
        val colors = arrayOf(intArrayOf(255, 0, 0), intArrayOf(0, 255, 0), intArrayOf(0, 0, 255), intArrayOf(255, 255, 255))
        for (row in 0..3) {
            for (column in 0..3) {
                val color = colors[row / 2 * 2 + column / 2]
                val offset = 3 + row * 24 + column * 6
                for (component in 0..2) rgba.put(offset + component, color[component].toByte())
                rgba.put(offset + 3, 255.toByte())
            }
        }
        val y = ByteBuffer.wrap(ByteArray(24) { 77 }).apply { position(2) }
        val chroma = ByteArray(14) { 77 }
        val target = EncoderYuvPlanes(
            EncoderImagePlane(y, 6, 1),
            EncoderImagePlane(ByteBuffer.wrap(chroma).apply { position(3) }, 8, 2),
            EncoderImagePlane(ByteBuffer.wrap(chroma).apply { position(2) }, 8, 2),
        )
        val input = InputFixture(target)
        submitEncoderRgba(input, EncoderImagePlane(rgba.asReadOnlyBuffer(), 24, 6), 4, 4, 321)
        assertContentEquals(byteArrayOf(63, 63, 173.toByte(), 173.toByte()), y.array().copyOfRange(2, 6))
        assertContentEquals(byteArrayOf(32, 32, 235.toByte(), 235.toByte()), y.array().copyOfRange(14, 18))
        assertEquals(102.toByte(), chroma[3])
        assertEquals(240.toByte(), chroma[2])
        assertEquals(42.toByte(), chroma[5])
        assertEquals(26.toByte(), chroma[4])
        assertEquals(240.toByte(), chroma[11])
        assertEquals(118.toByte(), chroma[10])
        assertEquals(128.toByte(), chroma[13])
        assertEquals(128.toByte(), chroma[12])
        for (index in chroma.indices.filterNot { it in setOf(2, 3, 4, 5, 10, 11, 12, 13) }) assertEquals(77.toByte(), chroma[index])
        assertEquals(listOf(Triple(7, 24, 321L)), input.queued)
        assertEquals(3, rgba.position())
        assertEquals(2, y.position())
    }

    @Test fun chromaRepresentsTheWholeBlockInsteadOfOnlyTheTopLeftPixel() {
        val source = EncoderImagePlane(
            ByteBuffer.wrap(
                byteArrayOf(
                    255.toByte(), 0, 0, 255.toByte(), 0, 255.toByte(), 0, 255.toByte(),
                    0, 0, 255.toByte(), 255.toByte(), 255.toByte(), 255.toByte(), 255.toByte(), 255.toByte(),
                ),
            ),
            8,
            4,
        )
        val target = contiguousTarget()
        submitEncoderRgba(InputFixture(target), source, 2, 2, 10)
        assertEquals(128.toByte(), target.u.buffer.get(0))
        assertEquals(128.toByte(), target.v.buffer.get(0))
    }

    @Test fun actualSelectedCodecUsesItsWireMatrixForStandardRedPixels() {
        val source = EncoderImagePlane(
            ByteBuffer.wrap(
                ByteArray(16).apply {
                    for (position in indices step 4) {
                        this[position] = 255.toByte()
                        this[position + 3] = 255.toByte()
                    }
                },
            ),
            8,
            4,
        )
        for ((mime, expected) in listOf(
            "video/x-vnd.on2.vp8" to intArrayOf(81, 90, 240),
            "video/x-vnd.on2.vp9" to intArrayOf(63, 102, 240),
            "video/avc" to intArrayOf(63, 102, 240),
            "video/hevc" to intArrayOf(63, 102, 240),
            "video/av01" to intArrayOf(63, 102, 240),
        )) {
            val target = contiguousTarget()
            submitEncoderRgba(InputFixture(target), source, 2, 2, 10, encoderInputColorMatrix(mime))
            assertEquals(expected[0].toByte(), target.y.buffer.get(0), mime)
            assertEquals(expected[1].toByte(), target.u.buffer.get(0), mime)
            assertEquals(expected[2].toByte(), target.v.buffer.get(0), mime)
        }
    }

    @Test fun unavailableInputImageIsReturnedAsEmptyBeforeFailureEscapes() {
        val input = InputFixture(null)
        assertFailsWith<IllegalStateException> { submitEncoderRgba(input, blackSource(), 2, 2, 11) }
        assertEquals(listOf(Triple(7, 0, 11L)), input.queued)
    }

    @Test fun invalidPlanesFailBeforeWritingAndReturnTheInputIndex() {
        val valid = contiguousTarget()
        for (bad in listOf(
            valid.copy(u = valid.u.copy(buffer = ByteBuffer.allocate(0))),
            valid.copy(v = valid.v.copy(buffer = valid.v.buffer.asReadOnlyBuffer())),
            valid.copy(y = valid.y.copy(rowStride = 1)),
            valid.copy(y = valid.y.copy(pixelStride = 0)),
        )) {
            val input = InputFixture(bad)
            assertFailsWith<IllegalArgumentException> { submitEncoderRgba(input, blackSource(), 2, 2, 12) }
            assertEquals(listOf(Triple(7, 0, 12L)), input.queued)
            assertContentEquals(ByteArray(4), valid.y.buffer.array(), "validation precedes all pixel writes")
        }
    }

    @Test fun queueFailurePreservesTheOriginalErrorIfReturningOwnershipAlsoFails() {
        val rejected = IllegalStateException("input queue rejected")
        val cleanup = IllegalStateException("codec retired")
        val input = InputFixture(contiguousTarget(), rejection = rejected, cleanup = cleanup)
        val failure = assertFailsWith<IllegalStateException> { submitEncoderRgba(input, blackSource(), 2, 2, 13) }
        assertSame(rejected, failure)
        assertEquals(listOf(cleanup), failure.suppressed.toList())
        assertEquals(listOf(Triple(7, 6, 13L), Triple(7, 0, 13L)), input.queued)
    }

    @Test fun noAvailableInputBufferDoesNotTouchImageOwnership() {
        val input = InputFixture(contiguousTarget(), available = false)
        assertEquals(false, submitEncoderRgba(input, blackSource(), 2, 2, 14))
        assertEquals(0, input.imageReads)
        assertEquals(emptyList(), input.queued)
    }

    @Test fun invalidDimensionsOrTimestampAreRejectedBeforeInputAdmission() {
        for ((width, height, timestamp) in listOf(
            Triple(1, 2, 1L),
            Triple(2, -2, 1L),
            Triple(Int.MAX_VALUE - 1, Int.MAX_VALUE - 1, 1L),
            Triple(2, 2, -1L),
        )) {
            val input = InputFixture(contiguousTarget())
            assertFailsWith<IllegalArgumentException> { submitEncoderRgba(input, blackSource(), width, height, timestamp) }
            assertEquals(0, input.imageReads)
            assertEquals(emptyList(), input.queued)
        }
    }

    @Test fun invalidRgbaRangeIsRejectedBeforeAnyDestinationWrite() {
        for (source in listOf(
            EncoderImagePlane(ByteBuffer.allocate(15), 8, 4),
            EncoderImagePlane(ByteBuffer.allocate(16), 8, 3),
            EncoderImagePlane(ByteBuffer.allocate(16).apply { position(1) }, 8, 4),
        )) {
            val target = contiguousTarget()
            val input = InputFixture(target)
            assertFailsWith<IllegalArgumentException> { submitEncoderRgba(input, source, 2, 2, 15) }
            assertEquals(listOf(Triple(7, 0, 15L)), input.queued)
            assertContentEquals(ByteArray(4), target.y.buffer.array())
        }
    }

    private fun blackSource() = EncoderImagePlane(ByteBuffer.allocate(16), 8, 4)
    private fun contiguousTarget() = EncoderYuvPlanes(
        EncoderImagePlane(ByteBuffer.allocate(4), 2, 1),
        EncoderImagePlane(ByteBuffer.allocate(1), 1, 1),
        EncoderImagePlane(ByteBuffer.allocate(1), 1, 1),
    )

    private class InputFixture(
        private val planes: EncoderYuvPlanes?,
        private val available: Boolean = true,
        private val rejection: Throwable? = null,
        private val cleanup: Throwable? = null,
    ) : EncoderInputAccess {
        val queued = mutableListOf<Triple<Int, Int, Long>>()
        var imageReads = 0
        override fun dequeue() = if (available) 7 else -1
        override fun image(index: Int): EncoderYuvPlanes? {
            imageReads++
            return planes
        }
        override fun queue(index: Int, size: Int, timestampUs: Long) {
            queued += Triple(index, size, timestampUs)
            (if (size == 0) cleanup else rejection)?.let { throw it }
        }
    }

    private class PlanarInput : EncoderInputAccess {
        val backing = ByteArray(24) { 77 }
        val planes = EncoderYuvPlanes(
            EncoderImagePlane(
                ByteBuffer.wrap(backing).apply {
                    position(1)
                    limit(11)
                },
                6,
                1,
            ),
            EncoderImagePlane(
                ByteBuffer.wrap(backing).apply {
                    position(16)
                    limit(18)
                },
                4,
                1,
            ),
            EncoderImagePlane(
                ByteBuffer.wrap(backing).apply {
                    position(20)
                    limit(22)
                },
                4,
                1,
            ),
        )
        val queued = mutableListOf<Triple<Int, Int, Long>>()
        override fun dequeue() = 7
        override fun image(index: Int) = planes
        override fun queue(index: Int, size: Int, timestampUs: Long) {
            queued += Triple(index, size, timestampUs)
        }
    }
}
