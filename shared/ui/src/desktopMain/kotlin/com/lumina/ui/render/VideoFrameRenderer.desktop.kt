package com.lumina.ui.render

import androidx.compose.ui.graphics.asComposeImageBitmap
import com.lumina.engine.decode.DesktopNativeFrames
import com.lumina.engine.protocol.PixelFormat
import com.lumina.engine.protocol.VideoFrame
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo

/**
 * One instance-owned Skia bitmap, reused across frames. Native sessions copy
 * their latest RGBA plane directly into its native allocation, avoiding JVM
 * frame arrays. Other protocols install their declared RGBA/BGRA pixels.
 * Canvas reads this renderer only during draw, so video does not recompose UI.
 */
actual class VideoFrameRenderer {
    private var skiaBitmap: Bitmap? = null
    private var cachedWidth: Int = 0
    private var cachedHeight: Int = 0
    private var cachedColorType: ColorType = ColorType.RGBA_8888
    private val nativeReader by lazy { DesktopNativeFrames.reader() }

    actual fun render(frame: VideoFrame): RenderedVideoFrame? {
        if (frame.format == PixelFormat.NV12) return null
        val width = frame.width
        val height = frame.height
        if (width <= 0 || height <= 0 || width > 16_384 || height > 16_384) return null
        val requiredBytes = width.toLong() * height * 4
        if (requiredBytes > 128L * 1024 * 1024) return null
        val nativePixels = frame.data.isEmpty() && frame.nativeSessionGeneration > 0
        if (frame.stride < width * 4) return null
        val sourceBytes = (height - 1).toLong() * frame.stride + width * 4L
        if (!nativePixels && (sourceBytes > 128L * 1024 * 1024 || frame.data.size < sourceBytes)) return null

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
            this.skiaBitmap?.close()
            Bitmap().also { bitmap ->
                bitmap.allocPixels(info)
                this.skiaBitmap = bitmap
                cachedWidth = width
                cachedHeight = height
                cachedColorType = colorType
            }
        }

        val copiedTimestamp = if (nativePixels) {
            val copied = skiaBitmap.peekPixels()?.use { pixels ->
                if (pixels.rowBytes != width * 4) return null
                nativeReader.copy(
                    frame.nativeSessionGeneration,
                    width,
                    height,
                    frame.timestampUs,
                    pixels.addr,
                    requiredBytes,
                ) ?: return null
            } ?: return null
            skiaBitmap.notifyPixelsChanged()
            copied.timestampUs
        } else {
            skiaBitmap.installPixels(info, frame.data, frame.stride)
            frame.timestampUs
        }
        // Compose snapshots the mutable bitmap when recording drawImageRect. Wrap
        // the owned buffer directly; a fresh wrapper also preserves frame updates
        // for consumers that render from derivedStateOf.
        return RenderedVideoFrame(skiaBitmap.asComposeImageBitmap(), copiedTimestamp)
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
