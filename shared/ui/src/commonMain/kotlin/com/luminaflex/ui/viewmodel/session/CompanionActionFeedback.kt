package com.luminaflex.ui.viewmodel.session

import com.luminaflex.engine.protocol.DesktopCompanionAction
import com.luminaflex.engine.protocol.DesktopCompanionSnapshot

data class CompanionActionFeedback(val message: String, val undo: DesktopCompanionAction? = null)

/** Only observable snapshot changes are described as applied. Key dispatch is merely accepted. */
internal fun companionActionFeedback(
    action: DesktopCompanionAction,
    before: DesktopCompanionSnapshot?,
    after: DesktopCompanionSnapshot,
): CompanionActionFeedback {
    if (action.type == "move_window_to_workspace") {
        val parts = action.target.orEmpty().split('@')
        val address = parts.firstOrNull()
        val destination = parts.getOrNull(1)?.toIntOrNull()
        val old = before?.windows?.find { it.address == address }
        val moved = after.windows.find { it.address == address }
        if (destination != null && moved?.workspaceId == destination) {
            val undo = if (parts.size == 2 &&
                old != null &&
                old.workspaceId > 0 &&
                old.workspaceId != destination &&
                "conditional_window_move" in after.capabilities &&
                after.workspaces.any { it.id == old.workspaceId }
            ) {
                DesktopCompanionAction("move_window_to_workspace", "$address@${old.workspaceId}@$destination")
            } else {
                null
            }
            return CompanionActionFeedback("Moved to workspace $destination", undo)
        }
    }
    if (action.type == "focus_window" && after.windows.any { it.address == action.target && it.focused }) {
        return CompanionActionFeedback("Window focused")
    }
    if (action.type == "workspace" && after.workspaces.any { it.id.toString() == action.target && it.active }) {
        return CompanionActionFeedback("Workspace ${action.target} opened")
    }
    return CompanionActionFeedback(if (action.type == "remote_key") "Key sent to app" else "Desktop accepted action")
}

internal fun CompanionActionFeedback.validUndo(snapshot: DesktopCompanionSnapshot?): DesktopCompanionAction? {
    val action = undo ?: return null
    val parts = action.target.orEmpty().split('@')
    if (parts.size != 3 || snapshot == null || "conditional_window_move" !in snapshot.capabilities) return null
    return action.takeIf {
        snapshot.windows.any { it.address == parts[0] && it.workspaceId == parts[2].toIntOrNull() } &&
            snapshot.workspaces.any { it.id == parts[1].toIntOrNull() }
    }
}
