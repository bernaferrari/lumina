package com.lumina.ui.render

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.lumina.engine.protocol.PixelFormat
import com.lumina.engine.protocol.VideoFrame
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo

/**
 * Desktop (JVM/Skia) renderer. A single Skia [Bitmap] backing store is owned by
 * the instance and reused across frames of the same dimensions + color type; pixels are
 * uploaded in place via [Bitmap.installPixels] and re-wrapped with
 * [Image.makeFromBitmap]. Compose Desktop rasterizes through Skia/Metal, so the
 * image is uploaded to the GPU before the next frame reuses the bitmap.
 *
 * The [render] path honors [VideoFrame.format]: BGRA frames (VideoToolbox's native output) are
 * sampled with [ColorType.BGRA_8888], RGBA frames with [ColorType.RGBA_8888]. Skia handles both
 * natively, so the upstream pipeline can hand us VideoToolbox's BGRA bytes directly and skip the
 * CPU `BGRA→RGBA` permutation that a format-blind renderer would force.
 *
 * Compose/skiko does not expose the Metal context required to safely adopt an
 * IOSurface into the same GPU context. The product therefore uses this active,
 * allocation-stable upload path instead of carrying an unavailable "zero-copy"
 * facade. BGRA sampling and backing-store reuse remove the avoidable CPU work;
 * the remaining native upload is measured by the normal frame/latency gates.
 *
 * [render] is invoked from the canvas's draw lambda (draw-phase invalidation),
 * so it runs on the UI thread at most once per draw pass and must stay
 * allocation-stable apart from the per-frame [Image] wrap.
 *
 * Scoping the bitmap to the instance (rather than a process-global mutable) keeps
 * concurrent sessions and multi-window viewers from aliasing the same buffer.
 */
actual class VideoFrameRenderer {
    private var skiaBitmap: Bitmap? = null
    private var cachedWidth: Int = 0
    private var cachedHeight: Int = 0
    private var cachedColorType: ColorType = ColorType.RGBA_8888

    actual fun render(frame: VideoFrame): ImageBitmap? {
        val width = frame.width
        val height = frame.height
        if (width <= 0 || height <= 0 || frame.data.isEmpty()) return null
        val requiredBytes = width * height * 4
        if (frame.data.size < requiredBytes) return null

        // Honor the declared pixel format: VideoToolbox emits BGRA, libvpx/dav1d emit RGBA.
        // Skia samples both natively, so mapping the format here lets the upstream pipeline skip
        // a CPU BGRA↔RGBA permutation it would otherwise have to perform before handing us bytes.
        val colorType = when (frame.format) {
            PixelFormat.BGRA -> ColorType.BGRA_8888
            else -> ColorType.RGBA_8888
        }
        val info = ImageInfo(width, height, colorType, ColorAlphaType.UNPREMUL)
        val skiaBitmap = if (
            cachedWidth == width &&
            cachedHeight == height &&
            cachedColorType == colorType &&
            this.skiaBitmap != null
        ) {
            this.skiaBitmap!!
        } else {
            Bitmap().also { bitmap ->
                bitmap.allocPixels(info)
                this.skiaBitmap = bitmap
                cachedWidth = width
                cachedHeight = height
                cachedColorType = colorType
            }
        }

        skiaBitmap.installPixels(info, frame.data, frame.stride)
        return Image.makeFromBitmap(skiaBitmap).toComposeImageBitmap()
    }

    /** Test hook: the instance-owned Skia backing store (distinct per renderer). */
    internal val backingBitmapForTest: Bitmap? get() = skiaBitmap

    /** Test hook: width last allocated into the backing store. */
    internal val backingWidthForTest: Int get() = cachedWidth

    /** Test hook: height last allocated into the backing store. */
    internal val backingHeightForTest: Int get() = cachedHeight

    /** Test hook: Skia color type last allocated into the backing store. */
    internal val backingColorTypeForTest: ColorType get() = cachedColorType
}
