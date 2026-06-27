package com.luminaflex.ui.render

import androidx.compose.ui.graphics.ImageBitmap

/**
 * macOS zero-copy presentation path: renders a hardware-decoded frame held as a retained
 * [CVPixelBuffer] (an IOSurface-backed BGRA texture) straight through Skia's **Metal** backend,
 * skipping the CPU `BGRA→RGBA→Skia Bitmap` copy the software [VideoFrameRenderer] performs.
 *
 * ## Pipeline
 *
 * The VideoToolbox decoder (rust/lumina-decode) hands us a retained `CVImageBufferRef` as a raw
 * pointer (see `VideoDecoder::decode_zero_copy` / `DecodedPixelBuffer::take_pixel_buffer_ptr`).
 * That pixel buffer is IOSurface-backed, so Skia can adopt it directly as a Metal texture with no
 * pixel readback — the "key win": Skia renders directly from the Metal texture.
 *
 * Because skiko 0.148.x does **not** expose any public GPU-image constructor — `Image(long)`,
 * `BackendTexture(long)` and `DirectContext(long)` are all module-internal, and
 * `BackendTexture.Companion` only offers a GL factory — the IOSurface→`MTLTexture`→`SkImage` step
 * cannot be assembled from Kotlin. It is delegated to the native [MetalTextureBridge], which owns
 * the Metal device/Skia context and either hands back a GPU-backed [ImageBitmap] or renders the
 * texture straight to a `CAMetalLayer` surface. See [MetalTextureBridge] for the native contract.
 *
 * The frame is `BGRA_8888` (VideoToolbox emits `kCVPixelFormatType_32BGRA`), so this path also
 * eliminates the software renderer's BGRA→RGBA channel permutation.
 *
 * ## Availability & fallback
 *
 * Until a native [MetalTextureBridge] is plugged in (or off macOS), [available] is false and
 * [render] returns `null`; callers must then use the software [VideoFrameRenderer] (RGBA upload)
 * path. The software path stays the universal fallback.
 *
 * ## Lifecycle
 *
 * [pixelBufferPtr] must stay retained (not released via the FFI) for the lifetime of the returned
 * [ImageBitmap] — i.e. until the next frame is rendered or the surface is torn down.
 */
class MetalVideoRenderer {
    /**
     * Native bridge that owns the Metal device/Skia context and performs the GPU-image adoption.
     * Defaults to [UnavailableMetalTextureBridge] (software fallback) until a native impl loads.
     */
    private val bridge: MetalTextureBridge = MetalTextureBridge.load()

    /** True only when zero-copy Metal presentation is usable on this host. */
    val available: Boolean
        get() = isMacOs && bridge.isAvailable()

    /**
     * Renders [pixelBufferPtr] (a retained `CVImageBufferRef`) zero-copy via Skia/Metal.
     *
     * @return the GPU-backed [ImageBitmap], or `null` when Metal is unavailable or the texture
     *   could not be created — the caller then falls back to [VideoFrameRenderer.render].
     */
    fun render(pixelBufferPtr: Long, width: Int, height: Int, timestampUs: Long): ImageBitmap? {
        if (!available || pixelBufferPtr == 0L || width <= 0 || height <= 0) return null
        return bridge.renderFromPixelBuffer(pixelBufferPtr, width, height)
    }
}

private val isMacOs: Boolean
    get() = System.getProperty("os.name")?.startsWith("Mac", ignoreCase = true) == true
