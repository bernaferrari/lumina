package com.lumina.ui.components.session

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.lumina.engine.protocol.RemoteCursor
import com.lumina.engine.protocol.RemoteCursorShape
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.min
import kotlin.math.roundToInt

internal val EmptyRemoteCursorFlow = MutableStateFlow<RemoteCursor?>(null)

/** A system cursor is instant; only its image follows the authenticated host. */
internal expect fun remoteSystemCursor(shape: RemoteCursorShape): PointerIcon?

/** Transparent system pointer, only for explicitly embedded host pictures. */
internal expect fun embeddedRemoteSystemCursor(): PointerIcon?

/** The host pointer as an image with its transparency intact. */
internal expect fun remoteCursorBitmap(shape: RemoteCursorShape): androidx.compose.ui.graphics.ImageBitmap?

internal fun Modifier.remoteCursorPresentation(
    flow: StateFlow<RemoteCursor?>,
    frameWidth: Int,
    frameHeight: Int,
    inputEnabled: Boolean,
    /**
     * Trackpad on a touch screen: where this device has put the pointer. It is drawn there at
     * once, and the computer's own position takes over again when the trackpad is idle.
     */
    pinnedPosition: androidx.compose.ui.geometry.Offset? = null,
    /** The picture's zoom, which the pointer is drawn inside of; see [MIN_POINTER_HEIGHT]. */
    zoom: Float = 1f,
    embeddedCursor: Boolean = false,
): Modifier = composed {
    val pinned by rememberUpdatedState(pinnedPosition)
    val currentZoom by rememberUpdatedState(zoom.coerceAtLeast(1f))
    val cursorState = remember(flow) { mutableStateOf<RemoteCursor?>(null) }
    LaunchedEffect(flow) { flow.collect { cursorState.value = it } }
    // Position changes invalidate drawing only, never the native cursor cache or composition.
    val shape by remember(flow) { derivedStateOf { cursorState.value?.shape } }
    val icon = remember(shape) { shape?.let(::remoteSystemCursor) }
    var inside by remember { mutableStateOf(false) }
    val focused = LocalWindowInfo.current.isWindowFocused
    val hiddenIcon = remember { embeddedRemoteSystemCursor() }
    val hideLocal = embeddedCursor && inputEnabled && focused && inside && hiddenIcon != null
    val local = !embeddedCursor && inputEnabled && focused && inside && icon != null
    val enabled by rememberUpdatedState(inputEnabled && focused)
    val cache = remember { DrawPhaseCursorCache(::remoteCursorBitmap) }
    this.pointerHoverIcon(
        when {
            hideLocal -> hiddenIcon!!
            local -> icon!!
            else -> PointerIcon.Default
        },
    )
        .pointerInput(frameWidth, frameHeight) {
            try {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val p = event.changes.firstOrNull { it.type == PointerType.Mouse } ?: continue
                        inside = event.type != PointerEventType.Exit &&
                            enabled &&
                            cursorInsideImage(
                                p.position.x,
                                p.position.y,
                                size.width,
                                size.height,
                                frameWidth,
                                frameHeight,
                            )
                    }
                }
            } finally {
                inside = false
            }
        }
        .drawWithContent {
            drawContent()
            val cursor = cursorState.value
            if (!embeddedCursor && cursor != null && cursor.visible && !local && frameWidth > 0 && frameHeight > 0) {
                cache.bitmapFor(cursor.shape)?.let { image ->
                    // Compositors hand over high-resolution pointer buffers without saying so
                    // (Hyprland: ~96px for a 24px pointer). Pointer sizes are standard, so a
                    // buffer over 32px is drawn at its true 24-32px desktop size.
                    val bufferScale = cursorBufferScale(cursor.shape.height)
                    val scale = min(size.width / frameWidth, size.height / frameHeight)
                    // Drawn inside the zoomed picture at its desktop size, so the pointer zooms
                    // with everything else, but never smaller on screen than a pointer you can
                    // find at a glance: a whole desktop on a phone shrinks it to a few pixels.
                    val desktopHeight = (cursor.shape.height / bufferScale).coerceAtLeast(1f)
                    val readable = MIN_POINTER_HEIGHT.toPx() / (desktopHeight * currentZoom)
                    val pointerScale = maxOf(scale, readable) / bufferScale
                    val at = pinned ?: androidx.compose.ui.geometry.Offset(cursor.x, cursor.y)
                    val left = (size.width - frameWidth * scale) / 2f
                    val top = (size.height - frameHeight * scale) / 2f
                    // Host cursor remains visible to touch, watch-only and other viewers.
                    clipRect(left, top, size.width - left, size.height - top) {
                        drawImage(
                            image,
                            dstOffset = IntOffset(
                                (left + at.x * frameWidth * scale - cursor.shape.hotspotX * pointerScale).roundToInt(),
                                (top + at.y * frameHeight * scale - cursor.shape.hotspotY * pointerScale).roundToInt(),
                            ),
                            dstSize = IntSize(
                                (cursor.shape.width * pointerScale).roundToInt().coerceAtLeast(1),
                                (cursor.shape.height * pointerScale).roundToInt().coerceAtLeast(1),
                            ),
                        )
                    }
                }
            }
        }
}

/** How many buffer pixels make one desktop pixel of pointer: 1 up to 32px, then whole steps. */
/** The smallest a remote pointer is drawn on screen, however small the picture. */
internal val MIN_POINTER_HEIGHT = 14.dp

internal fun cursorBufferScale(height: Int): Float = if (height <= 32) 1f else kotlin.math.ceil(height / 32f)

internal fun cursorInsideImage(x: Float, y: Float, width: Int, height: Int, frameWidth: Int, frameHeight: Int): Boolean {
    if (frameWidth <= 0 || frameHeight <= 0 || width <= 0 || height <= 0 || !x.isFinite() || !y.isFinite()) return false
    val scale = min(width.toFloat() / frameWidth, height.toFloat() / frameHeight)
    val left = (width - frameWidth * scale) / 2f
    val top = (height - frameHeight * scale) / 2f
    return x >= left && x < width - left && y >= top && y < height - top
}

private class DrawPhaseCursorCache(private val render: (RemoteCursorShape) -> androidx.compose.ui.graphics.ImageBitmap?) {
    private var shape: RemoteCursorShape? = null
    private var bitmap: androidx.compose.ui.graphics.ImageBitmap? = null
    fun bitmapFor(next: RemoteCursorShape): androidx.compose.ui.graphics.ImageBitmap? {
        if (next !== shape) {
            shape = next
            bitmap = render(next)
        }
        return bitmap
    }
}

/** Missing/transparent compositor images must never make local control invisible. */
internal fun cursorHasVisiblePixels(shape: RemoteCursorShape): Boolean =
    shape.rgba.indices.step(4).any { shape.rgba[it + 3].toInt() and 255 != 0 }

/** Cache alpha coverage by stable image identity, not by each host position. */
internal class CursorImageVisibility {
    private var shape: RemoteCursorShape? = null
    private var visible = false
    fun hasVisibleImage(next: RemoteCursorShape?): Boolean {
        if (shape !== next) {
            shape = next
            visible = next?.let(::cursorHasVisiblePixels) == true
        }
        return visible
    }
}
