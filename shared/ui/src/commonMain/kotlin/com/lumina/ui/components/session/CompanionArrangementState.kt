package com.lumina.ui.components.session

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.lumina.ui.text.UiText

/** Host capabilities the overview gates its workspace-move and window-state gestures on. */
internal const val COMPANION_MOVE_WINDOW_CAPABILITY = "move_window_to_workspace"
internal const val COMPANION_WINDOW_STATE_CAPABILITY = "window_state"

/** Discrete arrangement modes selectable in the overview's arrange sheet. */
internal const val COMPANION_ARRANGEMENT_MODE_WORKSPACE_MOVE = "workspace_move"
internal const val COMPANION_ARRANGEMENT_MODE_REORDER = "reorder"
internal const val COMPANION_ARRANGEMENT_MODE_RESIZE = "resize"
internal const val COMPANION_ARRANGEMENT_MODE_FULLSCREEN = "fullscreen"

/**
 * Gesture and geometry state for [CompanionWindowOverview], hoisted out of the
 * composable so the drag lifecycle and measured-target bookkeeping can be
 * exercised without composition. Only [arranging] and [arrangementMode] survive
 * process death (via [Saver]); everything else is drag-transient and resets
 * together with the active workspace.
 */
/** The arrangement status line: its copy, and whether it reports something the host can't do. */
internal data class CompanionArrangementStatus(val text: UiText, val error: Boolean = false)

internal class CompanionArrangementState(initialMode: String) {
    var arranging: Boolean by mutableStateOf(false)
    var arrangementMode: String by mutableStateOf(initialMode)
    var moveMenu: Boolean by mutableStateOf(false)
    var draggingAddress: String? by mutableStateOf(null)
    var draggingMode: String? by mutableStateOf(null)
    var dragPoint: Offset by mutableStateOf(Offset.Zero)
    var dragStart: Offset by mutableStateOf(Offset.Zero)
    var moveCancelled: Boolean by mutableStateOf(false)
    var gestureStatus: CompanionArrangementStatus? by mutableStateOf(null)
    var mapBounds: Rect by mutableStateOf(Rect.Zero)
    var handleBounds: Rect by mutableStateOf(Rect.Zero)
    var dropBounds: Rect by mutableStateOf(Rect.Zero)
    val destinationBounds = mutableStateMapOf<Int, Rect>()

    /** Measured workspace tile currently under the drag point, if any. */
    fun hoveredWorkspace(destinationIds: List<Int>): Int? = if (dropBounds.contains(dragPoint)) {
        destinationIds.firstOrNull { destinationBounds[it]?.contains(dragPoint) == true }
    } else {
        null
    }

    companion object {
        /** Saves the two user-chosen fields; transient gesture data is intentionally dropped. */
        val Saver: Saver<CompanionArrangementState, List<Any>> =
            Saver(
                save = { listOf(it.arranging, it.arrangementMode) },
                restore = { values ->
                    CompanionArrangementState(values[1] as String).apply { arranging = values[0] as Boolean }
                },
            )
    }
}

/**
 * Remembers [CompanionArrangementState] keyed on the active workspace, matching
 * the former rememberSaveable(active.id) reset behavior for the arrange sheet.
 */
@Composable
internal fun rememberCompanionArrangementState(activeWorkspaceId: Int, canMove: Boolean, canReorder: Boolean): CompanionArrangementState =
    rememberSaveable(activeWorkspaceId, saver = CompanionArrangementState.Saver) {
        CompanionArrangementState(
            when {
                canMove -> COMPANION_ARRANGEMENT_MODE_WORKSPACE_MOVE
                canReorder -> COMPANION_ARRANGEMENT_MODE_REORDER
                else -> COMPANION_ARRANGEMENT_MODE_RESIZE
            },
        )
    }
