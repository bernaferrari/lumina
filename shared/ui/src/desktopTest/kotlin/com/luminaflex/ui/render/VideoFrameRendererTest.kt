package com.luminaflex.ui.render

import com.luminaflex.engine.protocol.PixelFormat
import com.luminaflex.engine.protocol.VideoFrame
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * Locks the per-instance ownership of the Skia bitmap backing store.
 *
 * Regression: the previous implementation kept the cached [org.jetbrains.skia.Bitmap]
 * in a process-global mutable, so two concurrent sessions / two windows aliased the
 * SAME buffer and corrupted each other's frames. These tests assert each
 * [VideoFrameRenderer] owns its own buffer and reuses it across frames of equal size.
 */
class VideoFrameRendererTest {

    @Test
    fun render_returns_bitmap_for_valid_frame() {
        val renderer = VideoFrameRenderer()
        val out = renderer.render(rgbaFrame(width = 4, height = 4, timestampUs = 1, r = 255, g = 0, b = 0))
        assertNotNull(out)
        assertEquals(4, out.width)
        assertEquals(4, out.height)
    }

    @Test
    fun two_instances_do_not_share_bitmap_buffer() {
        val a = VideoFrameRenderer()
        val b = VideoFrameRenderer()
        a.render(rgbaFrame(4, 4, timestampUs = 1, r = 255, g = 0, b = 0))
        b.render(rgbaFrame(4, 4, timestampUs = 1, r = 0, g = 255, b = 0))

        val bitmapA = a.backingBitmapForTest
        val bitmapB = b.backingBitmapForTest
        assertNotNull(bitmapA)
        assertNotNull(bitmapB)
        // The fix: each session owns a distinct buffer, never a shared global.
        assertNotSame(bitmapA, bitmapB)
    }

    @Test
    fun reuses_bitmap_across_frames_of_equal_dimensions() {
        val renderer = VideoFrameRenderer()
        renderer.render(rgbaFrame(4, 4, timestampUs = 1, r = 255, g = 0, b = 0))
        val first = renderer.backingBitmapForTest
        assertNotNull(first)

        renderer.render(rgbaFrame(4, 4, timestampUs = 2, r = 0, g = 255, b = 0))

        // No per-frame allocation: the same backing store is reused in place.
        assertSame(first, renderer.backingBitmapForTest)
    }

    @Test
    fun reallocates_bitmap_when_dimensions_change() {
        val renderer = VideoFrameRenderer()
        renderer.render(rgbaFrame(4, 4, timestampUs = 1, r = 255, g = 0, b = 0))
        val small = renderer.backingBitmapForTest
        renderer.render(rgbaFrame(8, 8, timestampUs = 2, r = 0, g = 0, b = 255))
        val big = renderer.backingBitmapForTest

        assertNotNull(small)
        assertNotNull(big)
        assertNotSame(small, big)
        assertEquals(8, renderer.backingWidthForTest)
        assertEquals(8, renderer.backingHeightForTest)
    }

    @Test
    fun render_returns_null_for_invalid_frames() {
        val renderer = VideoFrameRenderer()
        assertNull(renderer.render(VideoFrame(0, 0, 1, ByteArray(0), stride = 0)))
        // Too few bytes for the declared dimensions.
        assertNull(renderer.render(VideoFrame(2, 2, 1, ByteArray(3), stride = 8)))
        assertNull(renderer.render(VideoFrame(2, 2, 1, ByteArray(0), stride = 8)))
    }

    private fun rgbaFrame(
        width: Int,
        height: Int,
        timestampUs: Long,
        r: Int,
        g: Int,
        b: Int,
    ): VideoFrame {
        val data = ByteArray(width * height * 4)
        var i = 0
        while (i < data.size) {
            data[i] = r.toByte()
            data[i + 1] = g.toByte()
            data[i + 2] = b.toByte()
            data[i + 3] = 0xFF.toByte() // opaque
            i += 4
        }
        return VideoFrame(
            width = width,
            height = height,
            timestampUs = timestampUs,
            data = data,
            stride = width * 4,
            format = PixelFormat.RGBA,
        )
    }
}
