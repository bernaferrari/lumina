package com.lumina.ui.components.session

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.RemotePointerMode
import com.lumina.engine.protocol.CollaboratorCursor
import com.lumina.engine.protocol.PixelFormat
import com.lumina.engine.protocol.VideoFrame
import com.lumina.ui.platform.gpuFrameNoticesArePresented
import com.lumina.ui.platform.prefersOnScreenKeyboard
import com.lumina.ui.platform.rememberLuminaHaptics
import com.lumina.ui.platform.supportsTabletViewportGestures
import com.lumina.ui.render.RenderedVideoFrame
import com.lumina.ui.res.*
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.roundToInt

@Composable
internal fun VideoFrameCanvas(
    frameState: State<VideoFrame?>,
    frameCache: DrawPhaseFrameCache,
    onFramePresented: (Long?) -> Unit = {},
    frameWidth: Int,
    frameHeight: Int,
    smoothScaling: Boolean = true,
    viewportZoom: Float = 1f,
    viewportPanX: Float = 0f,
    viewportPanY: Float = 0f,
    collaboratorCursorFlow: StateFlow<List<CollaboratorCursor>>,
    remoteCursorFlow: StateFlow<com.lumina.engine.protocol.RemoteCursor?> = EmptyRemoteCursorFlow,
    remoteInputEnabled: Boolean,
    embeddedCursor: Boolean = false,
    pointerMode: RemotePointerMode,
    trackpadCursorX: Float,
    trackpadCursorY: Float,
    collaborationPointerEnabled: Boolean,
    cursorColor: Color,
    trackpadCursorColor: Color,
    onPointerMove: (Float, Float, Boolean) -> Unit = { _, _, _ -> },
    onAbsoluteTap: (Float, Float) -> Unit = { _, _ -> },
    onAbsoluteMove: (Float, Float) -> Unit = { _, _ -> },
    onAbsoluteButtonDown: (Float, Float, Int) -> Unit = { _, _, _ -> },
    onAbsoluteButtonUp: (Int) -> Unit = {},
    onTrackpadTap: () -> Unit = {},
    onTrackpadDrag: (Float, Float, Float, Float) -> Unit = { _, _, _, _ -> },
    onRightClick: (Float, Float) -> Unit = { _, _ -> },
    onMouseScroll: (Int, Int) -> Unit = { _, _ -> },
    onViewportTransform: (Float, Float, Float) -> Unit = { _, _, _ -> },
    modifier: Modifier = Modifier,
) {
    val haptics = rememberLuminaHaptics()
    val cursorVisibility = remember { CursorImageVisibility() }

    Canvas(
        modifier =
        modifier
            .remoteCursorPresentation(
                remoteCursorFlow,
                frameWidth,
                frameHeight,
                remoteInputEnabled,
                pinnedPosition = if (pointerMode == RemotePointerMode.TRACKPAD && prefersOnScreenKeyboard) {
                    Offset(trackpadCursorX, trackpadCursorY)
                } else {
                    null
                },
                zoom = viewportZoom,
                embeddedCursor = embeddedCursor,
            )
            // The native pointer arbiter must see one-finger movement before the
            // viewport transform detector consumes it as a pan. It cancels
            // without consuming when a second pointer arrives, leaving pinch
            // and two-finger viewport gestures to the following modifier.
            .sessionVideoCanvasGestures(
                frameWidth,
                frameHeight,
                // On a touch screen in trackpad mode the whole video area takes these instead.
                remoteInputEnabled && !(pointerMode == RemotePointerMode.TRACKPAD && prefersOnScreenKeyboard),
                collaborationPointerEnabled && !(pointerMode == RemotePointerMode.TRACKPAD && prefersOnScreenKeyboard),
                pointerMode,
                haptics = haptics,
                supportsTabletGestures = supportsTabletViewportGestures,
                onPointerMove = onPointerMove,
                onAbsoluteTap = onAbsoluteTap,
                onAbsoluteMove = onAbsoluteMove,
                onAbsoluteButtonDown = onAbsoluteButtonDown,
                onAbsoluteButtonUp = onAbsoluteButtonUp,
                onTrackpadTap = onTrackpadTap,
                onTrackpadDrag = onTrackpadDrag,
                onRightClick = onRightClick,
                onMouseScroll = onMouseScroll,
            ),
    ) {
        // Draw-phase reads: reading snapshot state here re-executes only this
        // draw scope — a new frame or cursor move invalidates the draw phase,
        // never composition, layout, or the pointer-input coroutines above.
        val frame = frameState.value
        val bitmap = frameCache.bitmapFor(frame)
        val scale = minOf(size.width / frameWidth, size.height / frameHeight)
        val drawWidth = frameWidth * scale
        val drawHeight = frameHeight * scale
        val offsetX = (size.width - drawWidth) / 2f
        val offsetY = (size.height - drawHeight) / 2f
        bitmap?.let { image ->
            drawImage(
                image = image,
                dstOffset = IntOffset(offsetX.roundToInt(), offsetY.roundToInt()),
                dstSize = IntSize(drawWidth.roundToInt(), drawHeight.roundToInt()),
                filterQuality = if (smoothScaling) FilterQuality.High else FilterQuality.None,
            )
        }
        if (bitmap != null) {
            onFramePresented(frameCache.presentedTimestampUs)
        } else if (gpuFrameNoticesArePresented &&
            frame?.isDecodedPicture == true &&
            frame.nativeSessionGeneration > 0L &&
            frame.data.isEmpty()
        ) {
            onFramePresented(frame.timestampUs)
        }
        if (!embeddedCursor &&
            remoteInputEnabled &&
            pointerMode == RemotePointerMode.TRACKPAD &&
            prefersOnScreenKeyboard &&
            !cursorVisibility.hasVisibleImage(remoteCursorFlow.value?.shape)
        ) {
            val cx = offsetX + trackpadCursorX * drawWidth
            val cy = offsetY + trackpadCursorY * drawHeight
            // Desktop-sized: a real pointer is about 23 desktop pixels tall, so the arrow
            // scales with the picture, but never smaller on screen than MIN_POINTER_HEIGHT.
            val readable = MIN_POINTER_HEIGHT.toPx() / (POINTER_ARROW_DESKTOP_HEIGHT * viewportZoom.coerceAtLeast(1f))
            drawPointerArrow(Offset(cx, cy), pixelsPerDesktopPixel = maxOf(drawWidth / frameWidth.coerceAtLeast(1), readable))
        }
        collaboratorCursorFlow.value.filter { it.active }.forEach { cursor ->
            val cx = offsetX + cursor.x * drawWidth
            val cy = offsetY + cursor.y * drawHeight
            drawCircle(
                color = cursorColor,
                radius = 9f,
                center = Offset(cx, cy),
            )
            drawCircle(
                color = Color.White,
                radius = 3f,
                center = Offset(cx, cy),
            )
        }
    }
}

/**
 * Draw-phase render cache for [VideoFrameCanvas]. Both new frames and cursor
 * updates invalidate the Canvas draw scope; successful frames skip pixel uploads
 * on cursor-only redraws. Failed uploads keep compatible pixels and retry on
 * the next draw, while owner/layout changes discard the previous image.
 */
internal class DrawPhaseFrameCache(private val render: (VideoFrame) -> RenderedVideoFrame?) {
    private var cachedNoticeKey: FrameRenderKey? = null
    private var cachedPixelKey: FrameRenderKey? = null
    private var cachedBitmap: ImageBitmap? = null

    val presentedTimestampUs: Long? get() = cachedPixelKey?.timestampUs

    fun bitmapFor(frame: VideoFrame?): ImageBitmap? {
        if (frame == null) {
            cachedNoticeKey = null
            cachedPixelKey = null
            cachedBitmap = null
            return null
        }
        val key = FrameRenderKey(frame.nativeSessionGeneration, frame.width, frame.height, frame.format, frame.stride, frame.timestampUs)
        // An impossible packed row is rejected before a layout change can evict
        // visible pixels. Only this owner's matching image geometry/format may
        // survive; valid stride changes still take the strict layout path below.
        if (key.hasMalformedPackedStride()) {
            if (cachedPixelKey?.sameImageAs(key) != true) {
                cachedNoticeKey = null
                cachedPixelKey = null
                cachedBitmap = null
            }
            return cachedBitmap
        }
        // Redrawing the same notice needs no upload. A later native notice for
        // pixels already copied also needs none; lower wall-clock PTS may be a
        // real new frame and must never be treated as stale merely by ordering.
        if (key == cachedNoticeKey ||
            (frame.data.isEmpty() && frame.nativeSessionGeneration > 0 && key == cachedPixelKey)
        ) {
            return cachedBitmap
        }
        if (cachedPixelKey?.compatibleWith(key) == false) {
            cachedNoticeKey = null
            cachedPixelKey = null
            cachedBitmap = null
        }
        render(frame)?.let { rendered ->
            cachedNoticeKey = key
            cachedPixelKey = key.copy(timestampUs = rendered.timestampUs)
            cachedBitmap = rendered.bitmap
        }
        return cachedBitmap
    }

    private data class FrameRenderKey(
        val owner: Long,
        val width: Int,
        val height: Int,
        val format: PixelFormat,
        val stride: Int,
        val timestampUs: Long,
    ) {
        fun sameImageAs(other: FrameRenderKey) =
            owner == other.owner && width == other.width && height == other.height && format == other.format

        fun compatibleWith(other: FrameRenderKey) = sameImageAs(other) && stride == other.stride

        fun hasMalformedPackedStride() =
            (format == PixelFormat.RGBA || format == PixelFormat.BGRA) && width > 0 && stride.toLong() < width.toLong() * 4
    }
}

/**
 * A plain arrow pointer for when the host sends no pointer image (the host normally sends
 * its real one): black with a white edge like most desktop cursors, sized like one, its tip
 * exactly on the point that a tap clicks.
 */
/** Height of [drawPointerArrow] in desktop pixels. */
private const val POINTER_ARROW_DESKTOP_HEIGHT = 23f

internal fun androidx.compose.ui.graphics.drawscope.DrawScope.drawPointerArrow(tip: Offset, pixelsPerDesktopPixel: Float) {
    // The path is 20 units tall; 1.15 desktop pixels per unit makes a 23px pointer.
    val k = (1.15f * pixelsPerDesktopPixel).coerceAtLeast(0.45.dp.toPx())
    val outline = androidx.compose.ui.graphics.Path().apply {
        moveTo(tip.x, tip.y)
        lineTo(tip.x, tip.y + 17f * k)
        lineTo(tip.x + 4.2f * k, tip.y + 13.2f * k)
        lineTo(tip.x + 7f * k, tip.y + 19.6f * k)
        lineTo(tip.x + 9.6f * k, tip.y + 18.5f * k)
        lineTo(tip.x + 6.9f * k, tip.y + 12.2f * k)
        lineTo(tip.x + 12.2f * k, tip.y + 12.2f * k)
        close()
    }
    // A soft shadow, then the white body and its dark outline.
    translate(left = 0.8f * k, top = 1.2f * k) { drawPath(outline, Color.Black.copy(alpha = 0.28f)) }
    drawPath(outline, Color(0xFF111111))
    drawPath(
        outline,
        Color.White,
        style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.2f * k, join = androidx.compose.ui.graphics.StrokeJoin.Round),
    )
}
