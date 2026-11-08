package com.lumina.ui.components.session

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.DesktopCompanionWindow
import com.lumina.ui.res.*
import com.lumina.ui.text.asString
import com.lumina.ui.text.fill
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

/*
 * Windows you can pick up. Every remote desktop treats the picture as pixels; Lumina knows
 * where each window is because Hyprland says so. Rest a finger on a window and it lifts:
 * drop it on another window to swap them, at the left or right edge to send it to the
 * neighbouring workspace, on Close to close it, or pinch it to resize. Every outcome is
 * shown before you let go, and the host re-checks each one against the live desktop.
 */

internal const val COMPANION_CLOSE_WINDOW_CAPABILITY = "close_window"

/** Where a lifted window would go if released now. */
internal sealed interface LiftTarget {
    data class Swap(val address: String, val placement: CompanionWindowReorderPlacement) : LiftTarget
    data class Workspace(val id: Int, val side: Int) : LiftTarget
    data class Resize(val width: Int, val height: Int) : LiftTarget
    data object Close : LiftTarget
}

/** How the picture is laid out: enough to put a host window on the screen and back. */
internal data class LiveWindowFrame(val display: Size, val video: Size, val transform: SunshineViewportTransform) {
    /** A window's rectangle on screen, or null when the host gave no geometry. */
    fun rectOf(snapshot: DesktopCompanionSnapshot, window: DesktopCompanionWindow): Rect? {
        val viewport = snapshot.workspaceViewport ?: return null
        if (viewport.width <= 0 || viewport.height <= 0) return null
        val x = window.x ?: return null
        val y = window.y ?: return null
        val w = window.width?.takeIf { it > 0 } ?: return null
        val h = window.height?.takeIf { it > 0 } ?: return null
        fun project(hx: Int, hy: Int): Offset? {
            val nx = ((hx - viewport.x).toFloat() / viewport.width).coerceIn(0f, 1f)
            val ny = ((hy - viewport.y).toFloat() / viewport.height).coerceIn(0f, 1f)
            return SunshineViewportMath.videoPointToDisplay(display, video, transform, Offset(nx * video.width, ny * video.height))
        }
        val topLeft = project(x, y) ?: return null
        val bottomRight = project(x + w, y + h) ?: return null
        return Rect(topLeft, bottomRight)
    }

    /** Where the picture itself sits on screen, inside any letterbox. */
    fun imageRect(): Rect {
        val a = SunshineViewportMath.videoPointToDisplay(display, video, transform, Offset.Zero) ?: return Rect(Offset.Zero, display)
        val b = SunshineViewportMath.videoPointToDisplay(display, video, transform, Offset(video.width, video.height))
            ?: return Rect(Offset.Zero, display)
        return Rect(
            Offset(a.x.coerceAtLeast(0f), a.y.coerceAtLeast(0f)),
            Offset(b.x.coerceAtMost(display.width), b.y.coerceAtMost(display.height)),
        )
    }

    /** Screen pixels per host pixel, for turning a pinch into a size the host understands. */
    fun hostScale(snapshot: DesktopCompanionSnapshot): Float {
        val viewport = snapshot.workspaceViewport ?: return 1f
        val image = SunshineViewportMath.imageRect(display, video)
        if (image == Size.Zero || viewport.width <= 0) return 1f
        return image.width * transform.zoom.coerceIn(1f, 4f) / viewport.width
    }
}

/** The windows on the visible workspace, topmost first, with their place on screen. */
internal fun liveWindowRects(snapshot: DesktopCompanionSnapshot, frame: LiveWindowFrame): List<Pair<DesktopCompanionWindow, Rect>> {
    val active = snapshot.workspaces.firstOrNull { it.active }?.id ?: return emptyList()
    return snapshot.windows
        .filter { it.workspaceId == active }
        // Floating windows sit above the tiling, and the focused one above its peers.
        .sortedWith(compareByDescending<DesktopCompanionWindow> { it.floating }.thenByDescending { it.focused })
        .mapNotNull { window -> frame.rectOf(snapshot, window)?.let { window to it } }
}

internal fun liftAction(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    address: String,
    target: LiftTarget,
): DesktopCompanionAction? = when (target) {
    is LiftTarget.Swap -> windowArrangeAction(snapshot, enabled, address, WindowDropTarget.Swap(target.address, target.placement))
    is LiftTarget.Workspace -> windowArrangeAction(snapshot, enabled, address, WindowDropTarget.Move(target.id))
    is LiftTarget.Resize -> (
        companionWindowResizeGesture(snapshot, enabled, address, CompanionWindowResizeEdge.BOTTOM_RIGHT, target.width, target.height)
            as? CompanionWindowGestureResult.Commit
        )?.action?.scopedTo(snapshot)
    LiftTarget.Close ->
        if (enabled && COMPANION_CLOSE_WINDOW_CAPABILITY in snapshot.capabilities && isCompanionWindowAddress(address)) {
            DesktopCompanionAction(COMPANION_CLOSE_WINDOW_CAPABILITY, address).scopedTo(snapshot)
        } else {
            null
        }
}

/** The zones that appear around a lifted window, in screen pixels. */
internal data class LiftZones(val display: Size, val edge: Float, val close: Rect) {
    companion object {
        fun of(display: Size, edge: Float, closeWidth: Float, closeHeight: Float, closeMargin: Float) = LiftZones(
            display,
            edge,
            Rect(
                Offset((display.width - closeWidth) / 2f, display.height - closeMargin - closeHeight),
                Size(closeWidth, closeHeight),
            ),
        )
    }
}

/**
 * Where [point] would send [source]. A pinch wins once it means it; then the Close zone,
 * the side edges, and another window underneath. Anything the host can't do resolves to
 * nothing, so the overlay never promises what it can't deliver.
 */
internal fun resolveLiftTarget(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    source: DesktopCompanionWindow,
    point: Offset,
    scale: Float,
    rects: List<Pair<DesktopCompanionWindow, Rect>>,
    zones: LiftZones,
    hostScale: Float,
): LiftTarget? {
    fun LiftTarget.ifPossible() = takeIf { liftAction(snapshot, enabled, source.address, it) != null }
    if (kotlin.math.abs(scale - 1f) > 0.06f) {
        val w = source.width ?: return null
        val h = source.height ?: return null
        val viewport = snapshot.workspaceViewport
        val maxW = viewport?.width ?: (w * 3)
        val maxH = viewport?.height ?: (h * 3)
        val target = LiftTarget.Resize(
            (w * scale).roundToInt().coerceIn(160, maxW),
            (h * scale).roundToInt().coerceIn(120, maxH),
        )
        return target.ifPossible()
    }
    if (zones.close.inflate(12f).contains(point)) return LiftTarget.Close.ifPossible()
    if (point.x <= zones.edge || point.x >= zones.display.width - zones.edge) {
        val side = if (point.x <= zones.edge) -1 else 1
        return adjacentWorkspace(snapshot, side)?.let { LiftTarget.Workspace(it, side).ifPossible() }
    }
    val under = rects.firstOrNull { (window, rect) -> window.address != source.address && rect.contains(point) } ?: return null
    val placement = if (point.y < under.second.center.y) CompanionWindowReorderPlacement.BEFORE else CompanionWindowReorderPlacement.AFTER
    return LiftTarget.Swap(under.first.address, placement).ifPossible()
}

@Stable
internal class WindowLiftState {
    var source by mutableStateOf<DesktopCompanionWindow?>(null)
        internal set
    var sourceRect by mutableStateOf(Rect.Zero)
        internal set
    var finger by mutableStateOf(Offset.Zero)
        internal set
    var grab by mutableStateOf(Offset.Zero)
        internal set
    var scale by mutableStateOf(1f)
        internal set
    var target by mutableStateOf<LiftTarget?>(null)
        internal set
    val lifting: Boolean get() = source != null

    /** How much the window shrinks when picked up, so it never hides what it could be dropped on. */
    var pickup by mutableStateOf(1f)
        internal set

    /**
     * Where the lifted window is drawn, shrunk by [shrink] towards the finger: the point
     * you grabbed stays under your finger as it gets smaller.
     */
    fun ghost(shrink: Float = 1f): Rect {
        val k = scale * shrink
        val size = Size(sourceRect.width * k, sourceRect.height * k)
        return Rect(finger - grab * shrink, size)
    }

    internal fun clear() {
        source = null
        target = null
        scale = 1f
    }
}

/**
 * Watches touches on the picture before the remote-input layers do. A finger that rests
 * on a window, still, for most of a long press claims the gesture; everything else passes
 * through untouched, so taps, drags and pinches keep working as before.
 */
internal fun Modifier.windowLift(
    state: WindowLiftState,
    active: Boolean,
    snapshot: () -> DesktopCompanionSnapshot,
    enabled: () -> Boolean,
    frame: () -> LiveWindowFrame,
    zones: () -> LiftZones,
    onLift: () -> Unit,
    onTargetChange: () -> Unit,
    onCommit: (DesktopCompanionAction) -> Unit,
): Modifier = if (!active) {
    this
} else {
    pointerInput(state) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (down.type != androidx.compose.ui.input.pointer.PointerType.Touch) return@awaitEachGesture
            val rects = liveWindowRects(snapshot(), frame())
            val hit = rects.firstOrNull { it.second.contains(down.position) } ?: return@awaitEachGesture
            // Claim the hold a little before the remote-input layers would turn it into a mouse press.
            val hold = (viewConfiguration.longPressTimeoutMillis * 0.8f).toLong()
            val ended = withTimeoutOrNull(hold) {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == down.id }
                    if (change == null ||
                        !change.pressed ||
                        event.changes.count { it.pressed } > 1 ||
                        (change.position - down.position).getDistance() > viewConfiguration.touchSlop
                    ) {
                        return@withTimeoutOrNull true
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                true
            }
            if (ended != null) return@awaitEachGesture

            state.source = hit.first
            state.sourceRect = hit.second
            state.grab = down.position - hit.second.topLeft
            state.finger = down.position
            state.scale = 1f
            state.target = null
            val display = frame().display
            state.pickup = (display.width * 0.38f / maxOf(hit.second.width, hit.second.height * 0.8f)).coerceIn(0.35f, 1f)
            onLift()
            val velocity = VelocityTracker()
            var pinchStart = 0f
            var pinchBase = 1f
            var committed = false
            try {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    event.changes.forEach { it.consume() }
                    val pressed = event.changes.filter { it.pressed }
                    if (pressed.isEmpty()) break
                    if (pressed.size >= 2) {
                        val spread = (pressed[0].position - pressed[1].position).getDistance()
                        if (pinchStart <= 0f) {
                            pinchStart = spread.coerceAtLeast(1f)
                            pinchBase = state.scale
                        }
                        state.scale = (pinchBase * spread / pinchStart).coerceIn(0.4f, 2.5f)
                    } else {
                        pinchStart = 0f
                        val finger = pressed.firstOrNull { it.id == down.id } ?: pressed.first()
                        velocity.addPosition(finger.uptimeMillis, finger.position)
                        state.finger = finger.position
                    }
                    val current = snapshot()
                    val source = state.source ?: break
                    val f = frame()
                    val next =
                        resolveLiftTarget(current, enabled(), source, state.finger, state.scale, rects, zones(), f.hostScale(current))
                    if (next != state.target) {
                        state.target = next
                        if (next != null) onTargetChange()
                    }
                }
                val source = state.source
                val target = state.target
                if (source != null && target != null) {
                    liftAction(snapshot(), enabled(), source.address, target)?.let {
                        committed = true
                        // Sent without the snapshot token: touching the picture moves the remote
                        // pointer, and Omarchy's focus-follows-mouse then changes the desktop, so a
                        // token would always be stale. The host still re-checks each window by
                        // address against the live desktop before swapping, moving or closing it.
                        onCommit(it.copy(generation = null, revision = null))
                    }
                }
            } finally {
                if (!committed) state.target = null
                state.clear()
            }
        }
    }
}

/** The lifted window, the targets around it, and what letting go would do. */
@Composable
internal fun WindowLiftOverlay(
    state: WindowLiftState,
    snapshot: DesktopCompanionSnapshot,
    frame: LiveWindowFrame,
    zones: LiftZones,
    modifier: Modifier = Modifier,
) {
    val l10nReleaseToClose = stringResource(Res.string.session_release_to_close)
    val l10nClose = stringResource(Res.string.session_close)
    val l10nSwap = stringResource(Res.string.session_swap)
    val l10nMoveTo = stringResource(Res.string.session_move_to)
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    AnimatedVisibility(state.lifting, modifier.fillMaxSize(), enter = fadeIn(), exit = fadeOut()) {
        val source = state.source ?: return@AnimatedVisibility
        val target = state.target
        val rects = remember(snapshot, frame) { liveWindowRects(snapshot, frame) }
        val accent = colors.primary
        val danger = colors.error
        // Picked up with a little spring: the window shrinks into a card under your finger.
        val shrink by androidx.compose.animation.core.animateFloatAsState(
            state.pickup,
            androidx.compose.animation.core.spring(dampingRatio = 0.72f, stiffness = 380f),
            label = "pickup",
        )
        val ghost = state.ghost(shrink)
        Box(Modifier.fillMaxSize()) {
            Canvas(Modifier.fillMaxSize()) {
                drawRect(Color.Black.copy(alpha = 0.38f))
                val corner = CornerRadius(6.dp.toPx())
                // The tiling, so you can see where things can go.
                rects.forEach { (window, rect) ->
                    if (window.address == source.address) return@forEach
                    val isTarget = (target as? LiftTarget.Swap)?.address == window.address
                    if (isTarget) drawRoundRect(accent.copy(alpha = 0.22f), rect.topLeft, rect.size, corner)
                    drawRoundRect(
                        if (isTarget) accent else Color.White.copy(alpha = 0.28f),
                        rect.topLeft,
                        rect.size,
                        corner,
                        style = Stroke(if (isTarget) 2.5.dp.toPx() else 1.dp.toPx()),
                    )
                }
                // Where it came from.
                drawRoundRect(
                    Color.White.copy(alpha = 0.5f),
                    state.sourceRect.topLeft,
                    state.sourceRect.size,
                    corner,
                    style = Stroke(1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f))),
                )
                // The window, in your hand, with a soft shadow under it.
                drawRoundRect(Color.Black.copy(alpha = 0.35f), ghost.topLeft + Offset(0f, 6.dp.toPx()), ghost.size, corner)
                val tone = if (target == LiftTarget.Close) danger else accent
                drawRoundRect(tone.copy(alpha = 0.18f), ghost.topLeft, ghost.size, corner)
                drawRoundRect(tone, ghost.topLeft, ghost.size, corner, style = Stroke(2.5.dp.toPx()))
            }

            // Side edges: the neighbouring workspaces, alongside the picture.
            val image = frame.imageRect()
            listOf(-1, 1).forEach { side ->
                val id = adjacentWorkspace(snapshot, side) ?: return@forEach
                val hot = (target as? LiftTarget.Workspace)?.side == side
                val fill by animateColorAsState(if (hot) accent.copy(alpha = 0.34f) else accent.copy(alpha = 0.10f), label = "edge")
                val left = if (side < 0) 0f else zones.display.width - zones.edge
                Box(
                    Modifier
                        .offset { IntOffset(left.roundToInt(), image.top.roundToInt()) }
                        .size(with(density) { zones.edge.toDp() }, with(density) { image.height.toDp() })
                        .background(fill),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier.size(28.dp)
                            .background(if (hot) accent else Color.Black.copy(alpha = 0.55f), RoundedCornerShape(4.dp))
                            .border(1.dp, accent, RoundedCornerShape(4.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "$id",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                            color = if (hot) colors.onPrimary else Color.White,
                        )
                    }
                }
            }

            // Close, kept to one deliberate place at the bottom.
            if (COMPANION_CLOSE_WINDOW_CAPABILITY in snapshot.capabilities) {
                val hot = target == LiftTarget.Close
                val fill by animateColorAsState(if (hot) danger else Color.Black.copy(alpha = 0.55f), label = "close")
                Box(
                    Modifier
                        .offset { IntOffset(zones.close.left.roundToInt(), zones.close.top.roundToInt()) }
                        .size(with(density) { zones.close.width.toDp() }, with(density) { zones.close.height.toDp() })
                        .background(fill, RoundedCornerShape(24.dp))
                        .border(1.dp, if (hot) danger else Color.White.copy(alpha = 0.35f), RoundedCornerShape(24.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (hot) l10nReleaseToClose else l10nClose,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                        color = if (hot) colors.onError else Color.White,
                    )
                }
            }

            // What letting go would do, on the window itself.
            val label = when (target) {
                is LiftTarget.Swap -> l10nSwap
                is LiftTarget.Workspace -> l10nMoveTo.fill(workspaceLabel(snapshot, target.id).asString())
                is LiftTarget.Resize -> stringResource(Res.string.sui_display_size, target.width, target.height)
                LiftTarget.Close -> l10nClose
                null -> source.title.ifBlank { windowAppName(source.app) }
            }
            // On Close the pill says it already.
            if (target != LiftTarget.Close) {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    Column(
                        Modifier.offset {
                            // Kept on screen, even when the window is carried to an edge.
                            val half = 90.dp.toPx()
                            IntOffset(
                                (ghost.center.x - half).coerceIn(0f, (zones.display.width - half * 2).coerceAtLeast(0f)).roundToInt(),
                                (ghost.center.y - 22.dp.toPx()).roundToInt(),
                            )
                        }.width(180.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            label,
                            Modifier
                                .background(
                                    if (target == LiftTarget.Close) {
                                        danger
                                    } else if (target != null) {
                                        accent
                                    } else {
                                        colors.surfaceContainerHigh
                                    },
                                    RoundedCornerShape(4.dp),
                                )
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                            color = when {
                                target == LiftTarget.Close -> colors.onError
                                target != null -> colors.onPrimary
                                else -> colors.onSurface
                            },
                            maxLines = 1,
                        )
                    }
                }
            }

            // A one-line reminder of everything you can do, until a target is chosen.
            if (target == null) {
                Row(
                    Modifier.align(Alignment.TopCenter).padding(top = 12.dp)
                        .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Text(
                        stringResource(Res.string.ui_drop_on_a_window_to_swap_edges_change_workspa_16f030),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White.copy(alpha = 0.85f),
                    )
                }
            }
        }
    }
}

/** Haptics for the lift: a firm tick when it picks up, a light one per new target. */
@Composable
internal fun rememberLiftHaptics(): Pair<() -> Unit, () -> Unit> {
    val haptics = LocalHapticFeedback.current
    val latest by rememberUpdatedState(haptics)
    return remember {
        Pair(
            { latest.performHapticFeedback(HapticFeedbackType.LongPress) },
            { latest.performHapticFeedback(HapticFeedbackType.TextHandleMove) },
        )
    }
}
