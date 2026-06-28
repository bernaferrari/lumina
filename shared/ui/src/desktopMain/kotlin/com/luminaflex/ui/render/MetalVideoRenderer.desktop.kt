package com.luminaflex.ui.render

import androidx.compose.ui.graphics.ImageBitmap

/**
 * macOS zero-copy presentation path: renders a hardware-decoded frame held as a retained
 * [CVPixelBuffer] (an IOSurface-backed BGRA texture) straight through Skia's **Metal** backend,
 * skipping the CPU `BGRA→RGBA→Skia Bitmap` path the software [VideoFrameRenderer] performs.
 *
 * ## Why the adoption runs entirely in native code
 *
 * The full `CVPixelBuffer → IOSurface → MTLTexture → SkImage` adoption cannot be assembled from
 * Kotlin on skiko 0.148.x:
 * - `org.jetbrains.skia.BackendTexture`'s `(ptr: Long)` constructor is **module-internal**
 *   (compiler-enforced, even though the JVM bytecode flag is `ACC_PUBLIC`), and
 *   `BackendTexture.Companion` only offers `makeGL(...)` — there is no public way to build the
 *   Metal `GrBackendTexture` that `Image.adoptTextureFrom` requires.
 * - `DirectContext.makeMetal` and `Image.adoptTextureFrom` *are* public, but without a public Metal
 *   `BackendTexture` they are unusable here. Building that backend texture needs
 *   `GrBackendTextures::MakeMetal`, a C++ Skia call that neither Kotlin nor Rust (which does not
 *   link Skia) can make.
 * - Compose/skiko also does not expose the `DirectContext`/`MTLDevice` its canvas renders with, so
 *   even a natively-adopted texture on a bridge-owned device cannot composite into the Compose
 *   canvas. The robust GPU path is therefore a native `CAMetalLayer` surface composited alongside
 *   Compose (or a future skiko/Compose that exposes its GPU context).
 *
 * All of which is why this class delegates the entire GPU step to a native [MetalTextureBridge]:
 * the bridge owns the Metal device/Skia context and returns a GPU-backed [ImageBitmap] (or renders
 * straight to a `CAMetalLayer`). See [MetalTextureBridge] for the native contract. The frame is
 * `BGRA_8888` (VideoToolbox emits `kCVPixelFormatType_32BGRA`), so a working bridge also eliminates
 * the software renderer's BGRA→RGBA permutation.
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
     * Native bridge that owns the Metal device/Skia context and performs the full GPU adoption.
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
