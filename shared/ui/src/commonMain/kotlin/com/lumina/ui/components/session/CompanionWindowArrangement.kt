package com.lumina.ui.components.session

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.ui.res.Res
import com.lumina.ui.res.sui_arrange_controls_disabled
import com.lumina.ui.res.sui_arrange_fullscreen_cancelled
import com.lumina.ui.res.sui_arrange_fullscreen_committed
import com.lumina.ui.res.sui_arrange_fullscreen_needs_window
import com.lumina.ui.res.sui_arrange_no_resize_dispatcher
import com.lumina.ui.res.sui_arrange_no_tile_reorder_dispatcher
import com.lumina.ui.res.sui_arrange_reorder_cancelled_outside
import com.lumina.ui.res.sui_arrange_reorder_cancelled_same
import com.lumina.ui.res.sui_arrange_reorder_committed_after
import com.lumina.ui.res.sui_arrange_reorder_committed_before
import com.lumina.ui.res.sui_arrange_reorder_needs_windows
import com.lumina.ui.res.sui_arrange_reorder_other_workspace
import com.lumina.ui.res.sui_arrange_resize_cancelled_outside
import com.lumina.ui.res.sui_arrange_resize_cancelled_unchanged
import com.lumina.ui.res.sui_arrange_resize_committed
import com.lumina.ui.res.sui_arrange_resize_needs_window
import com.lumina.ui.res.sui_arrange_resize_no_geometry
import com.lumina.ui.res.sui_arrange_the_target_window
import com.lumina.ui.res.sui_arrange_window_fallback
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import kotlin.math.roundToInt

/**
 * Optional host capabilities for direct tile arrangement.
 *
 * These are deliberately separate from workspace moves. A workspace move has a
 * positive workspace id as its target; tile arrangement always names both the
 * source window and the window-relative target. The host must advertise these
 * capabilities before the UI emits either action.
 */
internal const val COMPANION_REORDER_WINDOW_CAPABILITY = "reorder_window"
internal const val COMPANION_RESIZE_WINDOW_CAPABILITY = "resize_window"

internal enum class CompanionWindowOperation {
    REORDER_TILES,
    RESIZE_TILE,
    FULLSCREEN_WINDOW,
}

internal enum class CompanionWindowUnavailableReason {
    CONTROLS_DISABLED,
    HOST_CAPABILITY_NOT_ADVERTISED,
    INVALID_WINDOW_TARGET,
    GEOMETRY_UNAVAILABLE,
}

internal enum class CompanionWindowGestureCancelReason {
    RELEASE_OUTSIDE_TARGET,
    RELEASE_WITHOUT_CHANGE,
    SAME_WINDOW_TARGET,
}

internal enum class CompanionWindowReorderPlacement(val wireName: String) {
    BEFORE("before"),
    AFTER("after"),
}

internal enum class CompanionWindowResizeEdge(val wireName: String) {
    BOTTOM_RIGHT("bottom_right"),
}

/**
 * The result of resolving a completed arrangement gesture or its button
 * equivalent. [Unavailable] is intentional: the UI must not synthesize a
 * Hyprland keyboard chord when a host has no validated dispatcher.
 */
internal sealed interface CompanionWindowGestureResult {
    data class Commit(val action: DesktopCompanionAction, val message: UiText) : CompanionWindowGestureResult

    data class Cancel(val reason: CompanionWindowGestureCancelReason, val message: UiText) : CompanionWindowGestureResult

    data class Unavailable(val operation: CompanionWindowOperation, val reason: CompanionWindowUnavailableReason, val message: UiText) :
        CompanionWindowGestureResult
}

/** A window's app name for status copy, or the generic "window" when the host reports none. */
private fun windowName(app: String): UiText =
    windowAppName(app).takeIf { it.isNotBlank() }?.let(::verbatim) ?: uiText(Res.string.sui_arrange_window_fallback)

internal fun companionWindowReorderGesture(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    sourceAddress: String,
    targetAddress: String?,
    placement: CompanionWindowReorderPlacement,
): CompanionWindowGestureResult {
    val unavailable = companionWindowUnavailable(
        snapshot = snapshot,
        enabled = enabled,
        operation = CompanionWindowOperation.REORDER_TILES,
        capability = COMPANION_REORDER_WINDOW_CAPABILITY,
    )
    if (unavailable != null) return unavailable

    if (targetAddress == null) {
        return CompanionWindowGestureResult.Cancel(
            CompanionWindowGestureCancelReason.RELEASE_OUTSIDE_TARGET,
            uiText(Res.string.sui_arrange_reorder_cancelled_outside),
        )
    }
    val source = snapshot.windows.firstOrNull { it.address == sourceAddress }
    val target = snapshot.windows.firstOrNull { it.address == targetAddress }
    val activeWorkspaceId = snapshot.workspaces.firstOrNull { it.active }?.id
    if (!isCompanionWindowAddress(sourceAddress) ||
        source == null ||
        !isCompanionWindowAddress(targetAddress) ||
        target == null ||
        activeWorkspaceId == null ||
        source.workspaceId != activeWorkspaceId ||
        target.workspaceId != activeWorkspaceId
    ) {
        return CompanionWindowGestureResult.Unavailable(
            CompanionWindowOperation.REORDER_TILES,
            CompanionWindowUnavailableReason.INVALID_WINDOW_TARGET,
            uiText(Res.string.sui_arrange_reorder_needs_windows),
        )
    }
    if (source.address == target.address) {
        return CompanionWindowGestureResult.Cancel(
            CompanionWindowGestureCancelReason.SAME_WINDOW_TARGET,
            uiText(Res.string.sui_arrange_reorder_cancelled_same),
        )
    }
    if (source.workspaceId != target.workspaceId) {
        return CompanionWindowGestureResult.Unavailable(
            CompanionWindowOperation.REORDER_TILES,
            CompanionWindowUnavailableReason.INVALID_WINDOW_TARGET,
            uiText(Res.string.sui_arrange_reorder_other_workspace),
        )
    }

    return CompanionWindowGestureResult.Commit(
        action = DesktopCompanionAction(
            type = COMPANION_REORDER_WINDOW_CAPABILITY,
            target = "${source.address}@${target.address}@${placement.wireName}",
        ),
        message = uiText(
            when (placement) {
                CompanionWindowReorderPlacement.BEFORE -> Res.string.sui_arrange_reorder_committed_before
                CompanionWindowReorderPlacement.AFTER -> Res.string.sui_arrange_reorder_committed_after
            },
            windowName(source.app),
            windowAppName(target.app).takeIf { it.isNotBlank() }?.let(::verbatim) ?: uiText(Res.string.sui_arrange_the_target_window),
        ),
    )
}

internal fun companionWindowResizeGesture(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    address: String,
    edge: CompanionWindowResizeEdge,
    targetWidth: Int,
    targetHeight: Int,
    releasedInsideTarget: Boolean = true,
): CompanionWindowGestureResult {
    val unavailable = companionWindowUnavailable(
        snapshot = snapshot,
        enabled = enabled,
        operation = CompanionWindowOperation.RESIZE_TILE,
        capability = COMPANION_RESIZE_WINDOW_CAPABILITY,
    )
    if (unavailable != null) return unavailable
    if (!releasedInsideTarget) {
        return CompanionWindowGestureResult.Cancel(
            CompanionWindowGestureCancelReason.RELEASE_OUTSIDE_TARGET,
            uiText(Res.string.sui_arrange_resize_cancelled_outside),
        )
    }

    val window = snapshot.windows.firstOrNull { it.address == address }
    val width = window?.width
    val height = window?.height
    val activeWorkspaceId = snapshot.workspaces.firstOrNull { it.active }?.id
    if (!isCompanionWindowAddress(address) || window == null || activeWorkspaceId == null || window.workspaceId != activeWorkspaceId) {
        return CompanionWindowGestureResult.Unavailable(
            CompanionWindowOperation.RESIZE_TILE,
            CompanionWindowUnavailableReason.INVALID_WINDOW_TARGET,
            uiText(Res.string.sui_arrange_resize_needs_window),
        )
    }
    if (width == null || height == null || width <= 0 || height <= 0) {
        return CompanionWindowGestureResult.Unavailable(
            CompanionWindowOperation.RESIZE_TILE,
            CompanionWindowUnavailableReason.GEOMETRY_UNAVAILABLE,
            uiText(Res.string.sui_arrange_resize_no_geometry),
        )
    }
    if (targetWidth <= 0 || targetHeight <= 0 || (targetWidth == width && targetHeight == height)) {
        return CompanionWindowGestureResult.Cancel(
            CompanionWindowGestureCancelReason.RELEASE_WITHOUT_CHANGE,
            uiText(Res.string.sui_arrange_resize_cancelled_unchanged),
        )
    }

    return CompanionWindowGestureResult.Commit(
        action = DesktopCompanionAction(
            type = COMPANION_RESIZE_WINDOW_CAPABILITY,
            target = "${window.address}@${edge.wireName}@$targetWidth@$targetHeight",
        ),
        message = uiText(Res.string.sui_arrange_resize_committed, windowName(window.app)),
    )
}

/**
 * Resolve the center-drop fullscreen gesture without guessing a compositor
 * chord. The center zone is measured in the overview's own coordinate space;
 * the host still revalidates the window immediately before dispatch.
 */
internal fun companionWindowFullscreenGesture(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    address: String,
    releasedInCenter: Boolean,
): CompanionWindowGestureResult {
    val unavailable = companionWindowUnavailable(
        snapshot = snapshot,
        enabled = enabled,
        operation = CompanionWindowOperation.FULLSCREEN_WINDOW,
        capability = "window_state",
    )
    if (unavailable != null) return unavailable
    if (!releasedInCenter) {
        return CompanionWindowGestureResult.Cancel(
            CompanionWindowGestureCancelReason.RELEASE_OUTSIDE_TARGET,
            uiText(Res.string.sui_arrange_fullscreen_cancelled),
        )
    }

    val activeWorkspaceId = snapshot.workspaces.firstOrNull { it.active }?.id
    val window = snapshot.windows.firstOrNull { it.address == address }
    if (!isCompanionWindowAddress(address) ||
        window == null ||
        activeWorkspaceId == null ||
        window.workspaceId != activeWorkspaceId
    ) {
        return CompanionWindowGestureResult.Unavailable(
            CompanionWindowOperation.FULLSCREEN_WINDOW,
            CompanionWindowUnavailableReason.INVALID_WINDOW_TARGET,
            uiText(Res.string.sui_arrange_fullscreen_needs_window),
        )
    }

    return CompanionWindowGestureResult.Commit(
        action = DesktopCompanionAction("fullscreen_window", window.address),
        message = uiText(Res.string.sui_arrange_fullscreen_committed, windowName(window.app)),
    )
}

private fun companionWindowUnavailable(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    operation: CompanionWindowOperation,
    capability: String,
): CompanionWindowGestureResult.Unavailable? {
    if (!enabled || !snapshot.supported) {
        return CompanionWindowGestureResult.Unavailable(
            operation,
            CompanionWindowUnavailableReason.CONTROLS_DISABLED,
            uiText(Res.string.sui_arrange_controls_disabled),
        )
    }
    if (capability !in snapshot.capabilities) {
        return CompanionWindowGestureResult.Unavailable(
            operation,
            CompanionWindowUnavailableReason.HOST_CAPABILITY_NOT_ADVERTISED,
            uiText(
                if (operation == CompanionWindowOperation.RESIZE_TILE) {
                    Res.string.sui_arrange_no_resize_dispatcher
                } else {
                    Res.string.sui_arrange_no_tile_reorder_dispatcher
                },
            ),
        )
    }
    return null
}

internal fun isCompanionWindowAddress(address: String): Boolean = address.length <= 66 && Regex("0x[0-9a-fA-F]+").matches(address)

/** The center drop target intentionally leaves a generous, forgiving zone. */
internal fun companionWindowCenterDropContains(width: Float, height: Float, position: Offset, fraction: Float = 0.34f): Boolean {
    if (width <= 0f || height <= 0f || !fraction.isFinite()) return false
    val size = fraction.coerceIn(0.15f, 0.8f)
    val targetWidth = width * size
    val targetHeight = height * size
    val left = (width - targetWidth) / 2f
    val top = (height - targetHeight) / 2f
    return Rect(left, top, left + targetWidth, top + targetHeight).contains(position)
}

/** Returns the corner handle target using the same letterboxed map transform as the overview. */
internal fun companionWindowResizeHandleAt(
    tiles: List<CompanionWindowTile>,
    width: Float,
    height: Float,
    position: Offset,
    inset: Float,
    handleSize: Float,
): String? {
    val transform = companionWindowMapTransform(tiles, width, height, inset) ?: return null
    return tiles.asReversed().firstOrNull { tile ->
        val left = transform.origin.x + tile.left * transform.scale
        val top = transform.origin.y + tile.top * transform.scale
        val tileWidth = tile.width * transform.scale
        val tileHeight = tile.height * transform.scale
        Rect(
            left + tileWidth - handleSize,
            top + tileHeight - handleSize,
            left + tileWidth,
            top + tileHeight,
        ).contains(position)
    }?.address
}

/** Chooses before/after from the actual destination tile, never from workspace identity. */
internal fun companionWindowReorderPlacement(
    tiles: List<CompanionWindowTile>,
    width: Float,
    height: Float,
    position: Offset,
    targetAddress: String?,
    inset: Float,
): CompanionWindowReorderPlacement? {
    val target = tiles.firstOrNull { it.address == targetAddress } ?: return null
    val transform = companionWindowMapTransform(tiles, width, height, inset) ?: return null
    val left = transform.origin.x + target.left * transform.scale
    val top = transform.origin.y + target.top * transform.scale
    val targetRect = Rect(
        left,
        top,
        left + target.width * transform.scale,
        top + target.height * transform.scale,
    )
    if (!targetRect.contains(position)) return null
    return if (position.x < targetRect.center.x) CompanionWindowReorderPlacement.BEFORE else CompanionWindowReorderPlacement.AFTER
}

/** Converts a bottom-right handle drag into explicit desktop pixel dimensions. */
internal fun companionWindowResizeDimensions(
    windows: List<com.lumina.engine.protocol.DesktopCompanionWindow>,
    address: String,
    delta: Offset,
    mapWidth: Float,
    mapHeight: Float,
    inset: Float,
): Pair<Int, Int>? {
    val window = windows.firstOrNull { it.address == address } ?: return null
    val originalWidth = window.width ?: return null
    val originalHeight = window.height ?: return null
    val tiles = companionWindowLayout(windows)
    val transform = companionWindowMapTransform(tiles, mapWidth, mapHeight, inset) ?: return null
    if (transform.scale <= 0f) return null
    val valid = windows.filter { it.x != null && it.y != null && (it.width ?: 0) > 0 && (it.height ?: 0) > 0 }
    if (valid.isEmpty()) return null
    val left = valid.minOf { it.x!!.toDouble() }
    val top = valid.minOf { it.y!!.toDouble() }
    val desktopWidth = valid.maxOf { it.x!!.toDouble() + it.width!! } - left
    val desktopHeight = valid.maxOf { it.y!!.toDouble() + it.height!! } - top
    val extent = maxOf(desktopWidth, desktopHeight).toFloat()
    val width = (originalWidth + delta.x * extent / transform.scale).roundToInt().coerceAtLeast(1)
    val height = (originalHeight + delta.y * extent / transform.scale).roundToInt().coerceAtLeast(1)
    return width to height
}

private data class CompanionWindowMapTransform(val origin: Offset, val scale: Float)

private fun companionWindowMapTransform(
    tiles: List<CompanionWindowTile>,
    width: Float,
    height: Float,
    inset: Float,
): CompanionWindowMapTransform? {
    if (tiles.isEmpty() || width <= inset * 2f || height <= inset * 2f) return null
    val extentX = tiles.maxOf { it.left + it.width }
    val extentY = tiles.maxOf { it.top + it.height }
    if (!extentX.isFinite() || !extentY.isFinite() || extentX <= 0f || extentY <= 0f) return null
    val scale = minOf((width - inset * 2f) / extentX, (height - inset * 2f) / extentY)
    if (!scale.isFinite() || scale <= 0f) return null
    return CompanionWindowMapTransform(
        origin = Offset((width - extentX * scale) / 2f, (height - extentY * scale) / 2f),
        scale = scale,
    )
}
