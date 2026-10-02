package com.lumina.ui.components.session

import androidx.compose.ui.graphics.ImageBitmap
import com.lumina.engine.protocol.PixelFormat
import com.lumina.engine.protocol.VideoFrame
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
        VideoFrameRenderer().render(VideoFrame(width, height, 1, ByteArray(width * height * 4) { 255.toByte() }, width * 4)),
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
            }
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
        val cache = DrawPhaseFrameCache { if (++calls == 1) first else null }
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
        val cache = DrawPhaseFrameCache { if (++calls == 1) first else replacement }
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
        )) {
            val first = image()
            var calls = 0
            val cache = DrawPhaseFrameCache { if (++calls == 1) first else null }
            assertSame(first, cache.bitmapFor(frame()))
            assertNull(cache.bitmapFor(incompatible))
        }
    }

    @Test fun frameIdentityIncludesLayoutAndPixelFormat() {
        var calls = 0
        val cache = DrawPhaseFrameCache {
            calls++
            image(it.width, it.height)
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
}
