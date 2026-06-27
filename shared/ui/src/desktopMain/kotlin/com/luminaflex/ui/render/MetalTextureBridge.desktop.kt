package com.luminaflex.ui.render

import androidx.compose.ui.graphics.ImageBitmap

/**
 * Native contract bridging a retained `CVPixelBuffer` (IOSurface-backed BGRA texture) to Skia's
 * Metal backend. The default impl ([UnavailableMetalTextureBridge]) returns "unavailable", which
 * routes rendering through the software [VideoFrameRenderer]. Plug in a native-backed impl to
 * enable the zero-copy [MetalVideoRenderer] path.
 *
 * ## Why the bridge owns the GPU step
 *
 * skiko 0.148.x exposes **no public** GPU-image constructor: `Image(long)`, `BackendTexture(long)`
 * and `DirectContext(long)` are all module-internal, and `BackendTexture.Companion` only offers a
 * GL factory. So the JVM cannot assemble a Metal texture-backed `SkImage`. The full adoption —
 * `CVPixelBufferGetIOSurface` → `[device newTextureWithDescriptor:iosurface:]` →
 * `GrBackendTextures::MakeMetal` → `SkImages::AdoptTexture(ctx, tex, kTopLeft, kBGRA_8888)` — must
 * run in native code that links Skia directly (e.g. a `lumina-metal` JNI lib), producing a GPU
 * [ImageBitmap] or drawing straight to a `CAMetalLayer`.
 *
 * ## Native implementation contract
 *
 * ```text
 * // Per frame, given the retained CVImageBufferRef + the MTLDevice the Compose surface uses:
 * //   IOSurfaceRef surf = CVPixelBufferGetIOSurface(cvPixelBufferPtr);
 * //   id<MTLTexture> tex = [device newTextureWithDescriptor:desc iosurface:surf plane:0];
 * //   GrBackendTexture beTex = GrBackendTextures::MakeMetal(w, h, skia::GrMTLTextureInfo{tex});
 * //   sk_sp<SkImage> img = SkImages::AdoptTexture(grCtx, beTex, kTopLeft_GrSurfaceOrigin, kBGRA_8888);
 * // Wrap as the platform ImageBitmap and return it (or render directly to a CAMetalLayer).
 * Java_..._MetalTextureBridge_renderFromPixelBuffer(jlong cvPixelBufferPtr, jint w, jint h)
 * ```
 *
 * ## Same-device requirement (important)
 *
 * The `MTLDevice` used by the bridge **must be the same one** the Compose/Skiko surface renders
 * with, otherwise the adopted texture belongs to a foreign device and rendering fails or corrupts.
 * In practice this means the bridge should share (or query) the device from Compose's
 * `MetalRedrawer`/`MetalDevice`, or the presentation surface itself should be a `CAMetalLayer`
 * driven by this context.
 *
 * ## Wiring the pointer through the stack
 *
 * The retained pixel-buffer pointer originates in `VideoDecoder::decode_zero_copy` (Rust) and must
 * reach this renderer. Remaining wiring (outside this source set): expose a `pixelBufferPtr`/raw
 * pointer field on the FFI `LuminaVideoFrame` + hand-written `RustVideoFrame`/engine `VideoFrame`
 * (default `0L`), populate it in `process_video_packet` via `DecodedPixelBuffer::take_pixel_buffer_ptr`,
 * and have the desktop surface prefer `VideoFrameRenderer.renderFromPixelBuffer` when non-zero.
 * The existing software `VideoFrame` path stays the fallback.
 */
interface MetalTextureBridge {
    /** True when a Metal device + Skia bridge are usable on this host. */
    fun isAvailable(): Boolean

    /**
     * Adopts [pixelBufferPtr] (a retained `CVImageBufferRef`) as an IOSurface-backed Metal texture
     * and returns a GPU-backed [ImageBitmap], or `null` if the texture cannot be created. The
     * native implementation owns the Metal device/Skia context (see the contract above).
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
