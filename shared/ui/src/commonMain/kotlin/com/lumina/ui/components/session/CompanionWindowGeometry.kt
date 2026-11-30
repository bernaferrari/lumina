package com.lumina.ui.components.session

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.DesktopCompanionWindow
import com.lumina.ui.res.*

internal fun companionWindowNeighbor(snapshot: DesktopCompanionSnapshot, step: Int): DesktopCompanionWindow? {
    val active = snapshot.workspaces.firstOrNull { it.active } ?: return null
    val windows = snapshot.windows.filter { it.workspaceId == active.id }.distinctBy { it.address }.sortedBy { it.address }
    if (windows.size < 2) return null
    val index = windows.indexOfFirst { it.focused }.coerceAtLeast(0)
    return windows[((index + step) % windows.size + windows.size) % windows.size]
}

internal fun companionMoveAction(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    address: String,
    workspaceId: Int,
): DesktopCompanionAction? {
    if (!enabled || !snapshot.supported || COMPANION_MOVE_WINDOW_CAPABILITY !in snapshot.capabilities) return null
    val window = snapshot.windows.firstOrNull { it.address == address } ?: return null
    if (!Regex("0x[0-9a-fA-F]+").matches(address) || address.length > 66) return null
    if (workspaceId <= 0 || workspaceId == window.workspaceId || snapshot.workspaces.none { it.id == workspaceId }) return null
    return DesktopCompanionAction(COMPANION_MOVE_WINDOW_CAPABILITY, "$address@$workspaceId")
}

internal fun companionWindowStateAction(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    type: String,
    address: String,
): DesktopCompanionAction? {
    if (!enabled || !snapshot.supported || COMPANION_WINDOW_STATE_CAPABILITY !in snapshot.capabilities) return null
    if (type != "fullscreen_window" && type != "floating_window" && type != "close_window") return null
    if (type == "close_window" && "close_window" !in snapshot.capabilities) return null
    val activeWorkspace = snapshot.workspaces.firstOrNull { it.active }?.id ?: return null
    val window = snapshot.windows.firstOrNull { it.address == address } ?: return null
    if (window.workspaceId != activeWorkspace || !isCompanionWindowAddress(address)) return null
    return DesktopCompanionAction(type, address)
}

/** Resolves a completed drag against measured workspace targets; outside releases cancel. */
internal fun companionWindowDropTarget(
    dragPoint: Offset,
    dropBounds: Rect,
    destinationIds: List<Int>,
    destinationBounds: Map<Int, Rect>,
): Int? {
    if (!dropBounds.contains(dragPoint)) return null
    return destinationIds.firstOrNull { destinationBounds[it]?.contains(dragPoint) == true }
}

internal data class CompanionWindowTile(val address: String, val left: Float, val top: Float, val width: Float, val height: Float)

internal data class PositionedCompanionWindow(
    val window: DesktopCompanionWindow,
    val x: Double,
    val y: Double,
    val width: Double,
    val height: Double,
)

internal fun positionedCompanionWindows(windows: List<DesktopCompanionWindow>): List<PositionedCompanionWindow> =
    windows.mapNotNull { window ->
        val x = window.x ?: return@mapNotNull null
        val y = window.y ?: return@mapNotNull null
        val width = window.width ?: return@mapNotNull null
        val height = window.height ?: return@mapNotNull null
        if (width <= 0 || height <= 0) {
            null
        } else {
            PositionedCompanionWindow(window, x.toDouble(), y.toDouble(), width.toDouble(), height.toDouble())
        }
    }

/** Fit compositor bounds without assuming one monitor, positive coordinates, or a particular scale. */
internal fun companionWindowLayout(windows: List<DesktopCompanionWindow>): List<CompanionWindowTile> {
    val valid = positionedCompanionWindows(windows.take(256))
    if (valid.isEmpty()) return emptyList()
    val left = valid.minOf { it.x }
    val top = valid.minOf { it.y }
    val width = valid.maxOf { it.x + it.width } - left
    val height = valid.maxOf { it.y + it.height } - top
    val extent = maxOf(width, height)
    if (!extent.isFinite() || extent <= 0.0) return emptyList()
    return valid.map {
        CompanionWindowTile(
            it.window.address,
            ((it.x - left) / extent).toFloat(),
            ((it.y - top) / extent).toFloat(),
            (it.width / extent).toFloat(),
            (it.height / extent).toFloat(),
        )
    }
}

/** Hit testing uses the same letterboxed compositor geometry as the map. */
internal fun companionWindowAt(tiles: List<CompanionWindowTile>, width: Float, height: Float, position: Offset, inset: Float): String? {
    if (tiles.isEmpty() || width <= inset * 2 || height <= inset * 2) return null
    val extentX = tiles.maxOf { it.left + it.width }
    val extentY = tiles.maxOf { it.top + it.height }
    if (!extentX.isFinite() || !extentY.isFinite() || extentX <= 0f || extentY <= 0f) return null
    val scale = minOf((width - inset * 2) / extentX, (height - inset * 2) / extentY)
    val origin = Offset((width - extentX * scale) / 2, (height - extentY * scale) / 2)
    return tiles.asReversed().firstOrNull { tile ->
        Rect(
            origin.x + tile.left * scale,
            origin.y + tile.top * scale,
            origin.x + (tile.left + tile.width) * scale,
            origin.y + (tile.top + tile.height) * scale,
        ).contains(position)
    }?.address
}
