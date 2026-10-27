package com.lumina.ui.components.session

import androidx.compose.ui.geometry.Rect
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.DesktopCompanionWindow
import com.lumina.ui.res.Res
import com.lumina.ui.res.sui_arrange_enter_to_move
import com.lumina.ui.res.sui_arrange_enter_to_place_after
import com.lumina.ui.res.sui_arrange_enter_to_place_before
import com.lumina.ui.res.sui_arrange_keyboard_hint
import com.lumina.ui.res.sui_arrange_release_outside_to_cancel
import com.lumina.ui.res.sui_arrange_release_to_move
import com.lumina.ui.res.sui_arrange_release_to_place_after
import com.lumina.ui.res.sui_arrange_release_to_place_before
import com.lumina.ui.res.sui_arrange_that_window
import com.lumina.ui.res.sui_workspace_lowercase
import com.lumina.ui.res.sui_workspace_number_name
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim

/**
 * Where a window being rearranged in the Windows panel would land. Both pointer drags and
 * keyboard grabs resolve to one of these, and only a release commits it.
 */
internal sealed interface WindowDropTarget {
    /** Send the window to another workspace. */
    data class Move(val workspaceId: Int) : WindowDropTarget

    /** Swap tiles with another window on the same workspace. */
    data class Swap(val targetAddress: String, val placement: CompanionWindowReorderPlacement) : WindowDropTarget
}

/** What the host advertised; the panel never offers an arrangement it cannot send. */
internal data class WindowArrangeAbilities(val move: Boolean, val reorder: Boolean, val windowState: Boolean) {
    val any: Boolean get() = move || reorder

    companion object {
        fun of(snapshot: DesktopCompanionSnapshot, enabled: Boolean): WindowArrangeAbilities {
            val live = enabled && snapshot.supported
            return WindowArrangeAbilities(
                move = live && COMPANION_MOVE_WINDOW_CAPABILITY in snapshot.capabilities,
                reorder = live && COMPANION_REORDER_WINDOW_CAPABILITY in snapshot.capabilities,
                windowState = live && COMPANION_WINDOW_STATE_CAPABILITY in snapshot.capabilities,
            )
        }
    }
}

/** A measured piece of the list: a workspace header, a window row, or an empty-workspace row. */
internal data class WindowArrangeRegion(val workspaceId: Int, val address: String?, val bounds: Rect)

/**
 * Resolve a pointer position against the measured list. Releasing over another workspace moves
 * the window there; over another row on its own workspace it swaps tiles (the upper half
 * places it before, the lower half after). Anywhere else is no target, which cancels.
 */
internal fun resolveWindowDropTarget(
    snapshot: DesktopCompanionSnapshot,
    abilities: WindowArrangeAbilities,
    sourceAddress: String,
    point: androidx.compose.ui.geometry.Offset,
    regions: Collection<WindowArrangeRegion>,
): WindowDropTarget? {
    val source = snapshot.windows.firstOrNull { it.address == sourceAddress } ?: return null
    val hit = regions.firstOrNull { it.bounds.contains(point) } ?: run {
        // Between items (dividers, group gaps) still counts for the workspace whose span covers it.
        val spans = regions.groupBy { it.workspaceId }.mapValues { (_, parts) ->
            parts.map {
                it.bounds
            }.reduce { a, b -> Rect(minOf(a.left, b.left), minOf(a.top, b.top), maxOf(a.right, b.right), maxOf(a.bottom, b.bottom)) }
        }
        val workspace = spans.entries.firstOrNull { it.value.contains(point) }?.key ?: return null
        WindowArrangeRegion(workspace, null, spans.getValue(workspace))
    }
    return if (hit.workspaceId == source.workspaceId) {
        val target = hit.address?.takeIf { it != sourceAddress } ?: return null
        if (!canSwapWindows(snapshot, abilities, source, target)) return null
        val placement = if (point.y < hit.bounds.center.y) CompanionWindowReorderPlacement.BEFORE else CompanionWindowReorderPlacement.AFTER
        WindowDropTarget.Swap(target, placement)
    } else {
        moveTargetOrNull(snapshot, abilities, source, hit.workspaceId)
    }
}

/**
 * One arrow-key step while a window is grabbed. Up and down walk its place in the current
 * workspace's tiling; left and right walk the workspaces. Stepping back to where it started
 * clears the target, so Enter would change nothing.
 */
internal fun stepWindowDropTarget(
    snapshot: DesktopCompanionSnapshot,
    abilities: WindowArrangeAbilities,
    groups: List<WindowPickerGroup>,
    sourceAddress: String,
    current: WindowDropTarget?,
    direction: WindowArrangeStep,
): WindowDropTarget? {
    val source = snapshot.windows.firstOrNull { it.address == sourceAddress } ?: return current
    return when (direction) {
        WindowArrangeStep.Up, WindowArrangeStep.Down -> {
            if (current is WindowDropTarget.Move) return current
            val siblings = groups.firstOrNull { it.workspaceId == source.workspaceId }?.windows.orEmpty()
            val from = siblings.indexOfFirst { it.address == sourceAddress }
            if (from < 0) return current
            // The slot the window would occupy, counted in the list as it is now.
            val slot = when (current) {
                is WindowDropTarget.Swap -> siblings.indexOfFirst { it.address == current.targetAddress }.takeIf { it >= 0 } ?: from
                else -> from
            }
            val next = (slot + if (direction == WindowArrangeStep.Down) 1 else -1).coerceIn(0, siblings.lastIndex)
            if (next == from) return null
            val target = siblings[next]
            if (!canSwapWindows(snapshot, abilities, source, target.address)) return current
            WindowDropTarget.Swap(
                target.address,
                if (next < from) CompanionWindowReorderPlacement.BEFORE else CompanionWindowReorderPlacement.AFTER,
            )
        }
        WindowArrangeStep.Left, WindowArrangeStep.Right -> {
            if (!abilities.move) return current
            val ids = groups.map { it.workspaceId }.filter { it > 0 && snapshot.workspaces.any { w -> w.id == it } }
            if (ids.isEmpty()) return current
            val here = (current as? WindowDropTarget.Move)?.workspaceId ?: source.workspaceId
            val index = ids.indexOf(here).let { if (it < 0) ids.indexOf(source.workspaceId) else it }
            val next = ids.getOrNull(index + if (direction == WindowArrangeStep.Right) 1 else -1) ?: return current
            if (next == source.workspaceId) null else moveTargetOrNull(snapshot, abilities, source, next) ?: current
        }
    }
}

internal enum class WindowArrangeStep { Up, Down, Left, Right }

/** The one host action a committed target sends, or null when the host can't take it. */
internal fun windowArrangeAction(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    sourceAddress: String,
    target: WindowDropTarget,
): DesktopCompanionAction? = when (target) {
    is WindowDropTarget.Move -> companionMoveAction(snapshot, enabled, sourceAddress, target.workspaceId)
    is WindowDropTarget.Swap -> (
        companionWindowReorderGesture(snapshot, enabled, sourceAddress, target.targetAddress, target.placement)
            as? CompanionWindowGestureResult.Commit
        )?.action
}?.scopedTo(snapshot)

/** Plain words for the status line and screen readers. */
internal fun windowDropTargetLabel(snapshot: DesktopCompanionSnapshot, target: WindowDropTarget?, dragging: Boolean): UiText =
    when (target) {
        null -> uiText(if (dragging) Res.string.sui_arrange_release_outside_to_cancel else Res.string.sui_arrange_keyboard_hint)
        is WindowDropTarget.Move -> uiText(
            if (dragging) Res.string.sui_arrange_release_to_move else Res.string.sui_arrange_enter_to_move,
            workspaceLabel(snapshot, target.workspaceId),
        )
        is WindowDropTarget.Swap -> {
            val other = snapshot.windows.firstOrNull { it.address == target.targetAddress }
            val name = other?.title?.ifBlank { windowAppName(other.app) }?.ifBlank { null }?.let(::verbatim)
                ?: uiText(Res.string.sui_arrange_that_window)
            val sentence = when (target.placement) {
                CompanionWindowReorderPlacement.BEFORE ->
                    if (dragging) Res.string.sui_arrange_release_to_place_before else Res.string.sui_arrange_enter_to_place_before
                CompanionWindowReorderPlacement.AFTER ->
                    if (dragging) Res.string.sui_arrange_release_to_place_after else Res.string.sui_arrange_enter_to_place_after
            }
            uiText(sentence, name)
        }
    }

internal fun workspaceLabel(snapshot: DesktopCompanionSnapshot, id: Int): UiText {
    val name = snapshot.workspaces.firstOrNull { it.id == id }?.name?.takeIf { it.isNotBlank() && it != id.toString() }
    return if (name == null) uiText(Res.string.sui_workspace_lowercase, id) else uiText(Res.string.sui_workspace_number_name, id, name)
}

/**
 * A committed arrangement shown ahead of the host's confirmation, so the list moves the moment
 * the user lets go. It is dropped as soon as a snapshot reflects it, or reverted if none does.
 */
internal data class PendingWindowArrangement(
    val sourceAddress: String,
    val target: WindowDropTarget,
    /** Source geometry when committed; a swap is confirmed once it changes. */
    val sourceX: Int?,
    val sourceY: Int?,
)

internal fun PendingWindowArrangement.isReflectedIn(snapshot: DesktopCompanionSnapshot): Boolean {
    val source = snapshot.windows.firstOrNull { it.address == sourceAddress } ?: return true
    return when (target) {
        is WindowDropTarget.Move -> source.workspaceId == target.workspaceId
        is WindowDropTarget.Swap -> source.x != sourceX || source.y != sourceY
    }
}

/**
 * The picker's groups as the user should see them: each workspace's windows in tiling order
 * (left to right, then top to bottom) so the list mirrors the screen, with a pending
 * arrangement already applied.
 */
internal fun arrangedWindowGroups(groups: List<WindowPickerGroup>, pending: PendingWindowArrangement?): List<WindowPickerGroup> {
    val tiled = groups.map { group -> group.copy(windows = tilingOrder(group.windows)) }
    pending ?: return tiled
    return when (val target = pending.target) {
        is WindowDropTarget.Move -> {
            val moving = tiled.flatMap { it.windows }.firstOrNull { it.address == pending.sourceAddress } ?: return tiled
            if (tiled.none { it.workspaceId == target.workspaceId }) return tiled
            tiled.map { group ->
                val without = group.windows.filter { it.address != pending.sourceAddress }
                if (group.workspaceId == target.workspaceId) {
                    group.copy(windows = without + moving.copy(workspaceId = target.workspaceId, focused = false))
                } else {
                    group.copy(windows = without)
                }
            }
        }
        is WindowDropTarget.Swap -> tiled.map { group ->
            val list = group.windows.toMutableList()
            val from = list.indexOfFirst { it.address == pending.sourceAddress }
            val to = list.indexOfFirst { it.address == target.targetAddress }
            if (from < 0 || to < 0) {
                group
            } else {
                val moving = list.removeAt(from)
                val anchor = list.indexOfFirst { it.address == target.targetAddress }
                list.add(if (target.placement == CompanionWindowReorderPlacement.BEFORE) anchor else anchor + 1, moving)
                group.copy(windows = list)
            }
        }
    }
}

private fun tilingOrder(windows: List<DesktopCompanionWindow>): List<DesktopCompanionWindow> {
    val (placed, rest) = windows.partition { !it.floating && it.x != null && it.y != null }
    return placed.sortedWith(compareBy<DesktopCompanionWindow> { it.x }.thenBy { it.y }) + rest
}

private fun canSwapWindows(
    snapshot: DesktopCompanionSnapshot,
    abilities: WindowArrangeAbilities,
    source: DesktopCompanionWindow,
    targetAddress: String,
): Boolean {
    if (!abilities.reorder) return false
    // Any workspace: the host focuses the source first, which brings its workspace forward.
    val target = snapshot.windows.firstOrNull { it.address == targetAddress } ?: return false
    return target.workspaceId == source.workspaceId && source.address != target.address
}

private fun moveTargetOrNull(
    snapshot: DesktopCompanionSnapshot,
    abilities: WindowArrangeAbilities,
    source: DesktopCompanionWindow,
    workspaceId: Int,
): WindowDropTarget.Move? = if (
    abilities.move && workspaceId > 0 && workspaceId != source.workspaceId && snapshot.workspaces.any { it.id == workspaceId }
) {
    WindowDropTarget.Move(workspaceId)
} else {
    null
}
