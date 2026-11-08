package com.lumina.ui.components.session

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.PinnableContainer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.lumina.engine.protocol.DesktopCompanionWindow
import com.lumina.ui.res.Res
import com.lumina.ui.res.session_tile
import com.lumina.ui.res.session_window
import com.lumina.ui.text.fill
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

/**
 * Drag and keyboard-grab state for the Windows panel. One window is lifted at a time; the
 * target is recomputed as it moves and only committed on release (or Enter).
 */
@Stable
internal class WindowArrangeController {
    /** The lifted window, by address. */
    var source by mutableStateOf<String?>(null)
        private set

    /** True for a keyboard grab, false for a pointer drag. */
    var keyboard by mutableStateOf(false)
        private set
    var target by mutableStateOf<WindowDropTarget?>(null)
    var pending by mutableStateOf<PendingWindowArrangement?>(null)

    /** A window hovered in the list or on a map; both views light it up. */
    var hovered by mutableStateOf<String?>(null)

    /** The pointer, in root coordinates, while dragging. */
    var pointer by mutableStateOf(Offset.Zero)
        private set

    /** Where the pointer sits inside the ghost, so it doesn't jump when lifted. */
    var grab by mutableStateOf(Offset.Zero)
        private set
    var ghostWidth by mutableStateOf(0f)
        private set

    /** The panel's own origin, to place the ghost. */
    var origin by mutableStateOf(Offset.Zero)

    /** Measured list items. Plain map: reading it must not recompose anything. */
    val regions = mutableMapOf<String, WindowArrangeRegion>()

    /** Set by the panel each composition: resolves a pointer position against the live snapshot. */
    var resolve: (String, Offset) -> WindowDropTarget? = { _, _ -> null }

    val dragging: Boolean get() = source != null && !keyboard

    fun lifted(address: String): Boolean = source == address

    fun beginDrag(address: String, rootPoint: Offset, grabInGhost: Offset, width: Float) {
        source = address
        keyboard = false
        pointer = rootPoint
        grab = grabInGhost
        ghostWidth = width
        target = null
    }

    fun dragBy(delta: Offset) {
        val address = source ?: return
        pointer += delta
        target = resolve(address, pointer)
    }

    /** Re-resolve after the list scrolled under a still pointer. */
    fun refresh() {
        val address = source ?: return
        if (!keyboard) target = resolve(address, pointer)
    }

    fun beginKeyboard(address: String) {
        source = address
        keyboard = true
        target = null
    }

    /** Ends the gesture and returns what to commit, if anything. */
    fun finish(commit: Boolean): Pair<String, WindowDropTarget>? {
        val result = source?.let { address -> target?.let { address to it } }?.takeIf { commit }
        source = null
        keyboard = false
        target = null
        return result
    }
}

/** Registers a list item as a drop region for as long as it is composed. */
@Composable
internal fun Modifier.windowArrangeRegion(controller: WindowArrangeController, key: String, workspaceId: Int, address: String?): Modifier {
    DisposableEffect(controller, key) { onDispose { controller.regions.remove(key) } }
    return onGloballyPositioned { controller.regions[key] = WindowArrangeRegion(workspaceId, address, it.boundsInRoot()) }
}

/**
 * Makes a window row or map tile liftable. A mouse drags as soon as it moves past the touch
 * slop; a finger holds first, so scrolling the list still works. The item stays pinned while
 * lifted, so scrolling it out of view can't cancel the gesture.
 */
@Composable
internal fun Modifier.windowDragSource(
    controller: WindowArrangeController,
    address: String,
    enabled: Boolean,
    minimumGhostWidth: Dp,
    pinnable: PinnableContainer?,
    onDrop: (String, WindowDropTarget) -> Unit,
    onCancel: () -> Unit,
): Modifier {
    if (!enabled) return this
    val latestDrop by rememberUpdatedState(onDrop)
    val latestCancel by rememberUpdatedState(onCancel)
    val latestPinnable by rememberUpdatedState(pinnable)
    val coordinates = remember { arrayOfNulls<LayoutCoordinates>(1) }
    val minimumWidth = with(LocalDensity.current) { minimumGhostWidth.toPx() }
    return onGloballyPositioned { coordinates[0] = it }.pointerInput(controller, address) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val start = if (down.type == PointerType.Touch) {
                awaitLongPressOrCancellation(down.id)
            } else {
                awaitTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
            } ?: return@awaitEachGesture
            val where = coordinates[0]?.takeIf { it.isAttached } ?: return@awaitEachGesture
            val width = maxOf(size.width.toFloat(), minimumWidth)
            // A narrow source (a map tile) gets a full-size ghost centred under the pointer.
            val grab = if (size.width >= minimumWidth) start.position else Offset(width / 2f, 18.dp.toPx())
            controller.beginDrag(address, where.localToRoot(start.position), grab, width)
            start.consume()
            val handle = latestPinnable?.pin()
            try {
                val released = drag(start.id) { change ->
                    controller.dragBy(change.positionChange())
                    change.consume()
                }
                val committed = controller.finish(commit = released)
                if (committed != null) latestDrop(committed.first, committed.second) else latestCancel()
            } finally {
                if (controller.lifted(address)) {
                    controller.finish(commit = false)
                    latestCancel()
                }
                handle?.release()
            }
        }
    }
}

/** The lifted window, following the pointer above the list. */
@Composable
internal fun WindowDragGhost(controller: WindowArrangeController, window: DesktopCompanionWindow, reducedMotion: Boolean) {
    val l10nWindow = stringResource(Res.string.session_window)
    val colors = MaterialTheme.colorScheme
    val lift by animateFloatAsState(
        if (controller.dragging) 1f else 0f,
        if (reducedMotion) tween(0) else spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
    )
    val density = LocalDensity.current
    Row(
        Modifier
            .offset {
                val at = controller.pointer - controller.origin - controller.grab
                IntOffset(at.x.roundToInt(), at.y.roundToInt())
            }
            .width(with(density) { controller.ghostWidth.toDp() })
            .graphicsLayer {
                val scale = 1f + 0.03f * lift
                scaleX = scale
                scaleY = scale
                alpha = 0.6f + 0.36f * lift
            }
            .background(colors.surfaceContainerHigh, RoundedCornerShape(4.dp))
            .border(1.dp, colors.primary, RoundedCornerShape(4.dp))
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        WindowAppGlyph(window, 18.dp, colors.primary)
        Text(
            window.title.ifBlank { window.app.ifBlank { l10nWindow } },
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        val target = controller.target
        Text(
            when (target) {
                is WindowDropTarget.Move -> "→ ${target.workspaceId}"
                is WindowDropTarget.Swap -> if (target.placement == CompanionWindowReorderPlacement.BEFORE) "↑" else "↓"
                null -> ""
            },
            style = MaterialTheme.typography.labelMedium,
            color = colors.primary,
        )
    }
}

/** A window's app icon from the host, or a matching line icon. */
@Composable
internal fun WindowAppGlyph(window: DesktopCompanionWindow, size: Dp, tint: androidx.compose.ui.graphics.Color) {
    val icon = remember(window.icon) { window.icon?.let { decodeCompanionIcon(it.dataBase64, it.mimeType, it.width, it.height) } }
    if (icon != null) {
        Image(icon, null, Modifier.size(size))
    } else {
        Icon(windowAppIcon(window.app), null, Modifier.size(size), tint = tint)
    }
}

/**
 * A workspace drawn as the host tiles it: each window at its real position and size, with its
 * icon. The focused window carries the accent; the hovered or lifted one lights up in both the
 * map and the list. Tiles can be clicked to focus and dragged like rows.
 */
@Composable
internal fun WorkspaceMiniMap(
    windows: List<DesktopCompanionWindow>,
    controller: WindowArrangeController,
    isMoveTarget: Boolean,
    maxHeight: Dp,
    reducedMotion: Boolean,
    enabled: Boolean,
    onFocus: (String) -> Unit,
    dragSource: @Composable Modifier.(String) -> Modifier,
) {
    val tiles = companionWindowLayout(windows.filter { !it.minimized }.sortedBy { it.focused })
    if (tiles.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    val extentX = tiles.maxOf { it.left + it.width }
    val extentY = tiles.maxOf { it.top + it.height }
    val swap = controller.target as? WindowDropTarget.Swap
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val height = minOf(maxWidth * (extentY / extentX), maxHeight)
        val width = height * (extentX / extentY)
        val frameColor by androidx.compose.animation.animateColorAsState(
            if (isMoveTarget) colors.primary else colors.outlineVariant.copy(alpha = 0.7f),
            tween(if (reducedMotion) 0 else 140),
        )
        Box(
            Modifier.width(width).height(height)
                .background(
                    if (isMoveTarget) colors.primary.copy(alpha = 0.08f) else colors.onSurface.copy(alpha = 0.025f),
                    RoundedCornerShape(3.dp),
                )
                .border(1.dp, frameColor, RoundedCornerShape(3.dp))
                .padding(2.dp),
        ) {
            val scaleX = (width - 4.dp) / extentX
            val scaleY = (height - 4.dp) / extentY
            tiles.forEach { tile ->
                val window = windows.first { it.address == tile.address }
                MiniMapTile(
                    window = window,
                    x = scaleX * tile.left,
                    y = scaleY * tile.top,
                    w = scaleX * tile.width,
                    h = scaleY * tile.height,
                    lifted = controller.lifted(window.address),
                    hovered = controller.hovered == window.address,
                    swapTarget = swap?.targetAddress == window.address,
                    controller = controller,
                    reducedMotion = reducedMotion,
                    enabled = enabled,
                    onFocus = { onFocus(window.address) },
                    dragSource = dragSource,
                )
            }
        }
    }
}

@Composable
private fun MiniMapTile(
    window: DesktopCompanionWindow,
    x: Dp,
    y: Dp,
    w: Dp,
    h: Dp,
    lifted: Boolean,
    hovered: Boolean,
    swapTarget: Boolean,
    controller: WindowArrangeController,
    reducedMotion: Boolean,
    enabled: Boolean,
    onFocus: () -> Unit,
    dragSource: @Composable Modifier.(String) -> Modifier,
) {
    val l10nTile = stringResource(Res.string.session_tile)
    val colors = MaterialTheme.colorScheme
    val motion = if (reducedMotion) tween<Dp>(0) else spring(stiffness = Spring.StiffnessMediumLow)
    val ax by animateDpAsState(x, motion)
    val ay by animateDpAsState(y, motion)
    val aw by animateDpAsState(w, motion)
    val ah by animateDpAsState(h, motion)
    val interaction = remember { MutableInteractionSource() }
    val hovering by interaction.collectIsHoveredAsState()
    DisposableEffect(hovering) {
        if (hovering) controller.hovered = window.address
        onDispose { if (controller.hovered == window.address) controller.hovered = null }
    }
    val lit = hovered || swapTarget
    Box(
        Modifier.offset(ax, ay).size(aw, ah).padding(1.5.dp)
            .alpha(if (lifted && controller.dragging) 0.35f else 1f)
            .background(
                when {
                    window.focused -> colors.primary.copy(alpha = 0.20f)
                    lit -> colors.onSurface.copy(alpha = 0.12f)
                    else -> colors.onSurface.copy(alpha = 0.05f)
                },
                RoundedCornerShape(2.dp),
            )
            .border(
                if (lit || lifted) 1.5.dp else 1.dp,
                when {
                    lifted || swapTarget -> colors.primary
                    window.focused -> colors.primary.copy(alpha = 0.8f)
                    hovered -> colors.primary.copy(alpha = 0.55f)
                    else -> colors.outlineVariant
                },
                RoundedCornerShape(2.dp),
            )
            .hoverable(interaction)
            .dragSource(window.address)
            .clickable(enabled = enabled, role = Role.Button, onClick = onFocus)
            .semantics { contentDescription = l10nTile.fill(window.title.ifBlank { windowAppName(window.app) }) },
        contentAlignment = Alignment.Center,
    ) {
        val glyph = minOf(aw, ah) - 8.dp
        if (glyph >=
            8.dp
        ) {
            WindowAppGlyph(window, minOf(glyph, 16.dp), if (window.focused || lit) colors.primary else colors.onSurfaceVariant)
        }
    }
}

/** Snapshot of where the panel sits, for the ghost overlay. */
internal fun Modifier.windowArrangeOrigin(controller: WindowArrangeController): Modifier =
    onGloballyPositioned { controller.origin = it.positionInRoot() }
