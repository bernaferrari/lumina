package com.luminaflex.ui.render

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.luminaflex.engine.protocol.VideoFrame
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo

/**
 * Desktop (JVM/Skia) renderer. A single Skia [Bitmap] backing store is owned by
 * the instance and reused across frames of the same dimensions; pixels are
 * uploaded in place via [Bitmap.installPixels] and re-wrapped with
 * [Image.makeFromBitmap]. Compose Desktop rasterizes through Skia/Metal, so the
 * image is uploaded to the GPU before the next frame reuses the bitmap.
 *
 * On macOS, [renderFromPixelBuffer] offers a zero-copy alternative: a retained `CVPixelBuffer`
 * from VideoToolbox is presented directly through Skia's Metal backend (see [MetalVideoRenderer]),
 * avoiding the CPU `BGRA→RGBA→Bitmap` copy entirely. This software [render] path remains the
 * universal fallback (and the only path when a Metal bridge is unavailable or the frame arrives
 * as RGBA bytes).
 *
 * Scoping the bitmap to the instance (rather than a process-global mutable) keeps
 * concurrent sessions and multi-window viewers from aliasing the same buffer.
 */
actual class VideoFrameRenderer {
    private var skiaBitmap: Bitmap? = null
    private var cachedWidth: Int = 0
    private var cachedHeight: Int = 0

    /**
     * Zero-copy Metal presentation backend. Lazily wraps the Metal/Skia path; inactive until a
     * native Metal bridge is available (see [MetalVideoRenderer]).
     */
    private val metalRenderer: MetalVideoRenderer = MetalVideoRenderer()

    actual fun render(frame: VideoFrame): ImageBitmap? {
        val width = frame.width
        val height = frame.height
        if (width <= 0 || height <= 0 || frame.data.isEmpty()) return null
        val requiredBytes = width * height * 4
        if (frame.data.size < requiredBytes) return null

        val info = ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.UNPREMUL)
        val skiaBitmap = if (cachedWidth == width && cachedHeight == height && this.skiaBitmap != null) {
            this.skiaBitmap!!
        } else {
            Bitmap().also { bitmap ->
                bitmap.allocPixels(info)
                this.skiaBitmap = bitmap
                cachedWidth = width
                cachedHeight = height
            }
        }

        skiaBitmap.installPixels(info, frame.data, frame.stride)
        return Image.makeFromBitmap(skiaBitmap).toComposeImageBitmap()
    }

    /**
     * Zero-copy Metal presentation path. Renders a retained `CVPixelBuffer` ([pixelBufferPtr], a
     * `CVImageBufferRef`) directly through Skia's Metal backend via [MetalVideoRenderer] — no CPU
     * BGRA→RGBA copy. Returns `null` when Metal is unavailable or the texture cannot be created;
     * the caller must then fall back to the software [render] path.
     *
     * This entry is desktop-only (the hardware pointer reaches the JVM through the FFI, see
     * [MetalTextureBridge] for the remaining wiring). The software [render] path is unchanged.
     */
    fun renderFromPixelBuffer(pixelBufferPtr: Long, width: Int, height: Int, timestampUs: Long): ImageBitmap? =
        metalRenderer.render(pixelBufferPtr, width, height, timestampUs)

    /** True when [renderFromPixelBuffer] can present frames zero-copy on this host. */
    val metalPresentationAvailable: Boolean get() = metalRenderer.available

    /** Test hook: the instance-owned Skia backing store (distinct per renderer). */
    internal val backingBitmapForTest: Bitmap? get() = skiaBitmap
    /** Test hook: width last allocated into the backing store. */
    internal val backingWidthForTest: Int get() = cachedWidth
    /** Test hook: height last allocated into the backing store. */
    internal val backingHeightForTest: Int get() = cachedHeight
}
