package com.lumina.ui.render

import androidx.compose.ui.graphics.ImageBitmap
import com.lumina.engine.protocol.VideoFrame

/** Timestamp describes these pixels; a coalesced native copy can be newer than its notice. */
data class RenderedVideoFrame(val bitmap: ImageBitmap, val timestampUs: Long)

/**
 * Per-session video frame renderer. Each instance owns its own decode/scratch
 * buffers so that concurrent sessions or multiple windows never share mutable
 * pixel backing stores — the previous implementation kept a single process-global
 * Skia/Android bitmap that corrupted across sessions.
 *
 * Instances are cheap and stateful: keep exactly one per [RemoteDesktopCanvas]
 * (e.g. via [androidx.compose.runtime.remember]) so buffers are reused across
 * frames instead of being allocated per frame (which previously caused GC thrash
 * at up to 60fps).
 */
expect class VideoFrameRenderer() {
    /**
     * Decodes [frame] into pixels and their timestamp, reusing internal buffers when the
     * dimensions are unchanged. Returns `null` for empty or invalid frames.
     */
    fun render(frame: VideoFrame): RenderedVideoFrame?
}
