package com.lumina.ui.components.session

import androidx.compose.ui.graphics.ImageBitmap
import com.lumina.engine.protocol.PixelFormat
import com.lumina.engine.protocol.VideoFrame
import com.lumina.ui.render.RenderedVideoFrame
import com.lumina.ui.render.VideoFrameRenderer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

class DrawPhaseFrameCacheTest {
    private fun frame(timestamp: Long = 1, owner: Long = 1) =
        VideoFrame(4, 4, timestamp, byteArrayOf(), 16, nativeSessionGeneration = owner)
    private fun image(width: Int = 4, height: Int = 4): ImageBitmap = assertNotNull(
        VideoFrameRenderer().render(VideoFrame(width, height, 1, ByteArray(width * height * 4) { 255.toByte() }, width * 4))?.bitmap,
    )

    @Test fun failedCopyKeepsCompatibleImageAndRetriesTheSameMetadata() {
        val first = image()
        val recovered = image()
        var calls = 0
        val cache = DrawPhaseFrameCache {
            calls++
            when (calls) {
                1 -> first
                2 -> null
                else -> recovered
            }?.let { bitmap -> RenderedVideoFrame(bitmap, it.timestampUs) }
        }
        assertSame(first, cache.bitmapFor(frame()))
        assertSame(first, cache.bitmapFor(frame()))
        assertEquals(1, calls, "Successful frames skip uploads on cursor-only redraws")
        assertSame(first, cache.bitmapFor(frame(timestamp = 2)))
        assertSame(recovered, cache.bitmapFor(frame(timestamp = 2)))
        assertEquals(3, calls)
    }

    @Test fun ownershipChangesAndNullFramesClearPreviousPixels() {
        val first = image()
        var calls = 0
        val cache = DrawPhaseFrameCache { if (++calls == 1) RenderedVideoFrame(first, it.timestampUs) else null }
        assertSame(first, cache.bitmapFor(frame()))
        assertNull(cache.bitmapFor(frame(owner = 2)))
        assertNull(cache.bitmapFor(null))
        assertNull(cache.bitmapFor(frame()))
        assertEquals(3, calls)
    }

    @Test fun nullFrameRequiresANewUploadEvenForTheSameTimestampAndOwner() {
        val first = image()
        val replacement = image()
        var calls = 0
        val cache = DrawPhaseFrameCache { RenderedVideoFrame(if (++calls == 1) first else replacement, it.timestampUs) }
        assertSame(first, cache.bitmapFor(frame()))
        assertNull(cache.bitmapFor(null))
        assertSame(replacement, cache.bitmapFor(frame()))
        assertEquals(2, calls)
    }

    @Test fun incompatibleLayoutCannotReusePixelsWhenItsRenderFails() {
        for (incompatible in listOf(
            frame().copy(width = 8, stride = 32),
            frame().copy(height = 8),
            frame().copy(format = PixelFormat.BGRA),
            frame().copy(stride = 20),
        )) {
            val first = image()
            var calls = 0
            val cache = DrawPhaseFrameCache { if (++calls == 1) RenderedVideoFrame(first, it.timestampUs) else null }
            assertSame(first, cache.bitmapFor(frame()))
            assertNull(cache.bitmapFor(incompatible))
        }
    }

    @Test fun malformedPackedStrideKeepsOnlyTheSameOwnersCompatiblePicture() {
        for (format in listOf(PixelFormat.RGBA, PixelFormat.BGRA)) {
            for (invalidStride in listOf(15, 0, -1, Int.MIN_VALUE)) {
                val renderer = VideoFrameRenderer()
                val cache = DrawPhaseFrameCache(renderer::render)
                val valid = frame().copy(data = ByteArray(64) { 255.toByte() }, format = format)
                val picture = assertNotNull(cache.bitmapFor(valid))
                val malformed = valid.copy(timestampUs = 2, stride = invalidStride)
                assertSame(picture, cache.bitmapFor(malformed), "Rejected $format stride $invalidStride must keep compatible pixels")
                assertSame(picture, cache.bitmapFor(malformed), "Repeated rejected metadata must not discard the picture")
                assertNull(
                    cache.bitmapFor(malformed.copy(nativeSessionGeneration = 2)),
                    "An invalid new owner must not expose old-owner pixels",
                )
                assertNull(cache.bitmapFor(malformed), "An invalid frame cannot resurrect pixels cleared by an ownership change")
                assertNotNull(cache.bitmapFor(valid.copy(timestampUs = 3)), "A subsequent valid frame must recover")
            }
        }
    }

    @Test fun malformedStrideWithChangedGeometryOrFormatCannotKeepThePreviousPicture() {
        for (changed in listOf(
            frame().copy(width = 8, stride = 15),
            frame().copy(height = 8, stride = 15),
            frame().copy(format = PixelFormat.BGRA, stride = 15),
        )) {
            val renderer = VideoFrameRenderer()
            val cache = DrawPhaseFrameCache(renderer::render)
            assertNotNull(cache.bitmapFor(frame().copy(data = ByteArray(64) { 255.toByte() })))
            assertNull(cache.bitmapFor(changed.copy(data = ByteArray(64) { 255.toByte() })))
        }
    }

    @Test fun frameIdentityIncludesLayoutAndPixelFormat() {
        var calls = 0
        val cache = DrawPhaseFrameCache {
            calls++
            RenderedVideoFrame(image(it.width, it.height), it.timestampUs)
        }
        val first = frame()
        for (changed in listOf(
            first,
            first.copy(width = 8, stride = 32),
            first.copy(height = 8),
            first.copy(format = PixelFormat.BGRA),
            first.copy(stride = 20),
            first.copy(timestampUs = 2),
        )) {
            cache.bitmapFor(changed)
            cache.bitmapFor(changed)
        }
        assertEquals(6, calls)
    }

    @Test fun copiedNewerNativePixelsSatisfyTheirLaterNoticeWithoutAnotherUpload() {
        val pixels42 = image()
        var calls = 0
        val cache = DrawPhaseFrameCache {
            calls++
            RenderedVideoFrame(pixels42, 42)
        }
        val notice41 = frame(timestamp = 41)
        assertSame(pixels42, cache.bitmapFor(notice41))
        assertSame(pixels42, cache.bitmapFor(notice41))
        assertSame(pixels42, cache.bitmapFor(frame(timestamp = 42)))
        assertEquals(1, calls, "Copied pixels42 must not be uploaded again for notice42")
        assertEquals(41L, notice41.timestampUs, "Pixel metadata must not mutate the notice")
    }

    @Test fun lowerWallClockTimestampStillUploadsANewNativeFrame() {
        val pixels42 = image()
        val pixels10 = image()
        var calls = 0
        val cache = DrawPhaseFrameCache {
            RenderedVideoFrame(if (++calls == 1) pixels42 else pixels10, if (calls == 1) 42L else 10L)
        }
        assertSame(pixels42, cache.bitmapFor(frame(timestamp = 41)))
        assertSame(pixels10, cache.bitmapFor(frame(timestamp = 10)))
        assertEquals(2, calls)
    }

    @Test fun copiedTimestampNeverSkipsAChangedOwnerOrLayout() {
        for (replacement in listOf(
            frame(timestamp = 42, owner = 2),
            frame(timestamp = 42).copy(width = 8, stride = 32),
            frame(timestamp = 42).copy(height = 8),
            frame(timestamp = 42).copy(format = PixelFormat.BGRA),
            frame(timestamp = 42).copy(stride = 20),
        )) {
            var calls = 0
            val cache = DrawPhaseFrameCache {
                calls++
                if (calls == 1) RenderedVideoFrame(image(), 42) else null
            }
            assertNotNull(cache.bitmapFor(frame(timestamp = 41)))
            assertNull(cache.bitmapFor(replacement))
            assertEquals(2, calls)
        }
    }

    @Test fun bytePayloadsStillUseExactNoticeIdentity() {
        var calls = 0
        val cache = DrawPhaseFrameCache {
            calls++
            RenderedVideoFrame(image(), 42)
        }
        val bytes = frame(timestamp = 41).copy(data = ByteArray(64))
        cache.bitmapFor(bytes)
        cache.bitmapFor(bytes.copy(timestampUs = 42))
        assertEquals(2, calls, "A byte payload is not a coalesced native pixel notice")
    }
}
