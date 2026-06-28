package com.luminaflex.ui.render

import androidx.compose.ui.graphics.ImageBitmap

/**
 * Native contract bridging a retained `CVPixelBuffer` (an IOSurface-backed BGRA texture produced
 * by VideoToolbox) to Skia's Metal backend. The default impl ([UnavailableMetalTextureBridge])
 * reports unavailable, which routes rendering through the software [VideoFrameRenderer]. Plug in a
 * native-backed impl to enable the zero-copy [MetalVideoRenderer] path.
 *
 * ## Why the bridge owns the entire GPU step
 *
 * The full `CVPixelBuffer → IOSurface → MTLTexture → SkImage` adoption cannot be assembled from
 * Kotlin on skiko 0.148.x. `org.jetbrains.skia.BackendTexture`'s `(ptr: Long)` constructor is
 * module-internal (compiler-enforced, despite being `ACC_PUBLIC` in bytecode), and
 * `BackendTexture.Companion` only offers `makeGL(...)` — there is no public way to build the Metal
 * `GrBackendTexture` that `Image.adoptTextureFrom` requires. (For the record, `DirectContext.makeMetal`
 * and `Image.adoptTextureFrom` *are* public, but are unusable without that backend texture.)
 * Building it needs `GrBackendTextures::MakeMetal`, a C++ Skia call neither Kotlin nor Rust can
 * make. The bridge therefore performs the whole adoption in native code (e.g. a `lumina-metal` JNI
 * lib that links Skia), producing a GPU-backed [ImageBitmap] or drawing straight to a
 * `CAMetalLayer`.
 *
 * ## Same-context requirement (the real integration constraint)
 *
 * An `SkImage` built via `adoptTextureFrom` is bound to the `DirectContext` it was created with,
 * and Skia only samples backend textures from that context. Compose/skiko does **not** expose the
 * `DirectContext`/`MTLDevice` its canvas renders with, so a texture adopted on a *bridge-owned*
 * context cannot be drawn through the Compose canvas. For a returned [ImageBitmap] to reach the
 * screen through Compose, the native bridge must use the **same** `MTLDevice` (and ideally the same
 * context) Compose uses; the robust alternative is to have the bridge render the IOSurface straight
 * to a `CAMetalLayer` surface composited alongside Compose. Until a native bridge that satisfies one
 * of these is loaded, [isAvailable] is false and the software path is used.
 *
 * ## Native implementation contract
 *
 * ```text
 * // Given the retained CVImageBufferRef + the MTLDevice the bridge selects:
 * //   IOSurfaceRef surf   = CVPixelBufferGetIOSurface(cvPixelBufferPtr);
 * //   id<MTLTexture> tex  = [device newTextureWithDescriptor:desc iosurface:surf plane:0];
 * //   GrBackendTexture be = GrBackendTextures::MakeMetal(w, h, GrMTLTextureInfo{tex});
 * //   sk_sp<SkImage> img  = SkImages::AdoptTexture(grCtx, be, kTopLeft, kBGRA_8888);
 * // Return img as the platform ImageBitmap (or render directly to a CAMetalLayer).
 * Java_..._MetalTextureBridge_renderFromPixelBuffer(jlong cvPixelBufferPtr, jint w, jint h)
 * ```
 *
 * ## Wiring the pointer through the stack
 *
 * The retained pixel-buffer pointer originates in `VideoDecoder::decode_zero_copy` (Rust) and must
 * reach this renderer. Remaining wiring (outside this source set): expose a `pixelBufferPtr` field
 * on the FFI `LuminaVideoFrame` + hand-written `RustVideoFrame`/engine `VideoFrame` (default `0L`),
 * populate it in `process_video_packet` via `DecodedPixelBuffer::take_pixel_buffer_ptr`, and have
 * the desktop surface prefer [VideoFrameRenderer.renderFromPixelBuffer] when non-zero. The existing
 * software [VideoFrame] path stays the fallback.
 */
interface MetalTextureBridge {
    /** True when a Metal device + Skia bridge are usable on this host. */
    fun isAvailable(): Boolean

    /**
     * Adopts [pixelBufferPtr] (a retained `CVImageBufferRef`) as an IOSurface-backed Metal texture
     * and returns a GPU-backed [ImageBitmap], or `null` if the texture cannot be created. The
     * native implementation owns the Metal device/Skia context and the full adoption (see the
     * contract above); it must keep the previous frame's texture alive across the draw and release
     * it on the next call.
     */
    fun renderFromPixelBuffer(pixelBufferPtr: Long, width: Int, height: Int): ImageBitmap?

    companion object {
        /**
         * Loads the Metal bridge. Currently returns the unavailable fallback; replace the body
         * with a native-backed implementation (see the contract above) to enable zero-copy.
         */
        fun load(): MetalTextureBridge = UnavailableMetalTextureBridge
    }
}

/** Default bridge: Metal is unavailable → callers use the software [VideoFrameRenderer] path. */
private object UnavailableMetalTextureBridge : MetalTextureBridge {
    override fun isAvailable(): Boolean = false
    override fun renderFromPixelBuffer(pixelBufferPtr: Long, width: Int, height: Int): ImageBitmap? = null
}
