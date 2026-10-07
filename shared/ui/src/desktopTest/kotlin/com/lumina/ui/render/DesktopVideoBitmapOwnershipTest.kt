package com.lumina.ui.render

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.graphics.asComposePaint
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.lumina.engine.protocol.PixelFormat
import com.lumina.engine.protocol.VideoFrame
import com.sun.jna.Pointer
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Picture
import org.jetbrains.skia.PictureRecorder
import org.jetbrains.skia.Rect
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DesktopVideoBitmapOwnershipTest {
    @Test fun returnedFramesWrapTheOwnedBufferWithoutSuppressingNewFrames() = withRenderer { renderer ->
        var previous: ImageBitmap? = null
        val colors = listOf(Color.Red, Color.Green, Color.Blue, Color.Red)
        for ((index, color) in colors.withIndex()) {
            val rendered = assertNotNull(renderer.render(frame(color, timestamp = index + 1L)))
            val owned = assertNotNull(renderer.backingBitmapForTest)
            assertSame(owned, rendered.bitmap.asSkiaBitmap(), "A frame must not allocate a converted Skia bitmap")
            assertFalse(owned.isImmutable, "Later native frame copies must be able to write the owned buffer")
            assertNotSame(previous, rendered.bitmap, "derivedStateOf consumers need a fresh frame wrapper")
            assertEquals(index + 1L, rendered.timestampUs)
            record(rendered.bitmap).use { picture -> assertEquals(color, pictureColor(picture)) }
            previous = rendered.bitmap
        }
    }

    @Test fun queuedComposeDrawOwnsItsPixelsAcrossNativeOverwriteAndResize() = withRenderer { renderer ->
        val rendered = assertNotNull(renderer.render(frame(Color.Red)))
        val owned = assertNotNull(renderer.backingBitmapForTest)
        record(rendered.bitmap).use { queued ->
            // Use the same borrowed native destination that DesktopNativeFrames.copy
            // writes synchronously. The queued Picture must not retain that mutable plane.
            assertNotNull(owned.peekPixels()).use { pixels ->
                val blue = frame(Color.Blue).data
                Pointer(pixels.addr).write(0, blue, 0, blue.size)
            }
            owned.notifyPixelsChanged()
            assertEquals(Color.Blue.toArgb(), owned.getColor(1, 1))
            assertEquals(Color.Red, pictureColor(queued), "An already recorded draw must retain its original pixels")

            val resized = assertNotNull(renderer.render(frame(Color.Green, width = 8, height = 8, timestamp = 2)))
            assertNotSame(owned, renderer.backingBitmapForTest)
            assertEquals(Color.Red, pictureColor(queued), "A queued draw must remain valid after its source Bitmap is closed")
            record(resized.bitmap).use { picture -> assertEquals(Color.Green, pictureColor(picture, size = 8)) }
        }
    }

    @Test fun rgbaAndBgraUnpremultipliedAlphaAndPaddedRowsDrawCorrectly() = withRenderer { renderer ->
        for ((index, format) in listOf(PixelFormat.RGBA, PixelFormat.BGRA).withIndex()) {
            val rendered = assertNotNull(
                renderer.render(frame(Color.Red.copy(alpha = 128f / 255), format = format, timestamp = index + 1L, padding = 8)),
            )
            record(rendered.bitmap).use { picture ->
                val actual = pictureColor(picture, background = Color.White)
                val expected = Color(255, 127, 127)
                assertTrue(abs(expected.red - actual.red) <= 1f / 255, "$format red: $actual")
                assertTrue(abs(expected.green - actual.green) <= 1f / 255, "$format green: $actual")
                assertTrue(abs(expected.blue - actual.blue) <= 1f / 255, "$format blue: $actual")
                assertEquals(1f, actual.alpha)
            }
        }
    }

    private fun withRenderer(test: (VideoFrameRenderer) -> Unit) {
        val renderer = VideoFrameRenderer()
        try {
            test(renderer)
        } finally {
            renderer.backingBitmapForTest?.close()
        }
    }

    private fun frame(
        color: Color,
        width: Int = 4,
        height: Int = 4,
        timestamp: Long = 1,
        format: PixelFormat = PixelFormat.RGBA,
        padding: Int = 0,
    ): VideoFrame {
        val stride = width * 4 + padding
        val data = ByteArray(height * stride) { 0xCC.toByte() }
        for (y in 0 until height) {
            for (x in 0 until width) {
                val offset = y * stride + x * 4
                data[offset] = ((if (format == PixelFormat.BGRA) color.blue else color.red) * 255).toInt().toByte()
                data[offset + 1] = (color.green * 255).toInt().toByte()
                data[offset + 2] = ((if (format == PixelFormat.BGRA) color.red else color.blue) * 255).toInt().toByte()
                data[offset + 3] = (color.alpha * 255).toInt().toByte()
            }
        }
        return VideoFrame(width, height, timestamp, data, stride = stride, format = format)
    }

    private fun record(bitmap: ImageBitmap): Picture = PictureRecorder().use { recorder ->
        val canvas = recorder.beginRecording(Rect.makeWH(bitmap.width.toFloat(), bitmap.height.toFloat()))
        org.jetbrains.skia.Paint().use { paint ->
            canvas.asComposeCanvas().drawImageRect(
                image = bitmap,
                srcOffset = IntOffset.Zero,
                srcSize = IntSize(bitmap.width, bitmap.height),
                dstOffset = IntOffset.Zero,
                dstSize = IntSize(bitmap.width, bitmap.height),
                paint = paint.asComposePaint().apply { filterQuality = FilterQuality.None },
            )
        }
        recorder.finishRecordingAsPicture()
    }

    private fun pictureColor(picture: Picture, size: Int = 4, background: Color = Color.Black): Color = Bitmap().use { target ->
        assertTrue(target.allocN32Pixels(size, size, false))
        Canvas(target).use { canvas ->
            canvas.clear(background.toArgb())
            picture.playback(canvas)
        }
        Color(target.getColor(1, 1))
    }
}
