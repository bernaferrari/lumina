package com.luminaflex.ui.render

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.luminaflex.engine.protocol.PixelFormat
import com.luminaflex.engine.protocol.VideoFrame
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
 * On macOS, [renderFromPixelBuffer] is the hardware (IOSurface) entry: a retained `CVPixelBuffer`
 * from VideoToolbox is adopted as a Metal texture via [MetalVideoRenderer]. It is inactive until a
 * native Metal bridge loads (see [MetalTextureBridge]); until then it returns `null` and callers
 * use this software [render] path, which remains the universal fallback.
 *
 * Scoping the bitmap to the instance (rather than a process-global mutable) keeps
 * concurrent sessions and multi-window viewers from aliasing the same buffer.
 */
actual class VideoFrameRenderer {
    private var skiaBitmap: Bitmap? = null
    private var cachedWidth: Int = 0
    private var cachedHeight: Int = 0
    private var cachedColorType: ColorType = ColorType.RGBA_8888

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

    /** Test hook: Skia color type last allocated into the backing store. */
    internal val backingColorTypeForTest: ColorType get() = cachedColorType
}
