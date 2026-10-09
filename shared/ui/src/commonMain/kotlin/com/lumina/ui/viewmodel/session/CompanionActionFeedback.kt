package com.lumina.ui.viewmodel.session

import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.DesktopCompanionWindow
import com.lumina.engine.protocol.ProtocolOperationFailure
import com.lumina.engine.protocol.ProtocolOperationFailureKind
import com.lumina.engine.rust.ConnectionFailureKind
import com.lumina.engine.rust.RustBridgeErrorMapping

data class CompanionActionFeedback(val message: String, val undo: DesktopCompanionAction? = null, val failed: Boolean = false)

internal data class CompanionActionFailure(val feedback: CompanionActionFeedback, val availabilityError: String?)

/** A leaf refusal is an action outcome, not evidence that the established desktop went away. */
internal fun companionActionFailure(
    action: DesktopCompanionAction,
    error: Throwable,
    connectionAvailable: Boolean,
): CompanionActionFailure {
    val operationKind = (error as? ProtocolOperationFailure)?.kind
    val connectionKind = if (operationKind == null) RustBridgeErrorMapping.classify(error) else null
    val unavailable = !connectionAvailable ||
        operationKind == ProtocolOperationFailureKind.UNAVAILABLE ||
        when (connectionKind) {
            ConnectionFailureKind.Auth, ConnectionFailureKind.Relay, ConnectionFailureKind.Timeout,
            ConnectionFailureKind.Refused, ConnectionFailureKind.HostNotFound, ConnectionFailureKind.Unreachable,
            ConnectionFailureKind.Transient, ConnectionFailureKind.Unsupported, is ConnectionFailureKind.Negotiation,
            -> true
            else -> false
        }
    val message = when {
        !connectionAvailable -> "The connection was interrupted. Reconnect to continue."
        connectionKind != null && unavailable -> "Desktop controls are unavailable. Reconnect to continue."
        // A host command deadline does not mean its input or video connection failed.
        operationKind in setOf(ProtocolOperationFailureKind.FAILED, ProtocolOperationFailureKind.UNAVAILABLE) &&
            RustBridgeErrorMapping.classify(error) == ConnectionFailureKind.Timeout ->
            "The computer did not finish this command. Check its state before trying again."
        // The host refuses an action aimed at a desktop that changed since it was shown.
        // The session refreshes on its own, so say what happened and what to do.
        error.isStaleDesktop() -> STALE_DESKTOP_MESSAGE
        operationKind != null -> friendlyCompanionError(error.message)
        action.type == "menu_action" -> "The app or command could not be completed."
        else -> "This desktop action could not be completed."
    }
    return CompanionActionFailure(CompanionActionFeedback(message, failed = true), message.takeIf { unavailable })
}

internal const val STALE_DESKTOP_MESSAGE = "The desktop changed just then. It’s up to date now, so try again."

/**
 * What a desktop-controls failure means, in words a person can act on. The host's own
 * messages are written for logs ("companion request timed out; timed out waiting on
 * channel"), so they never reach the screen as they are.
 */
internal fun friendlyCompanionError(raw: String?): String {
    val text = raw.orEmpty().lowercase()
    return when {
        text.isBlank() -> "That didn’t work. Try again."
        "stale" in text -> STALE_DESKTOP_MESSAGE
        "timed out" in text || "timeout" in text -> "Your computer took too long to answer. Lumina keeps trying; check that it’s awake."
        "permission" in text || "not allowed" in text || "denied" in text ->
            "This device isn’t allowed to do that. You can change what it may do on the computer."
        "hyprland" in text || "unsupported" in text || "not supported" in text ->
            "Desktop controls aren’t available on this computer right now."
        "unavailable" in text || "closed" in text || "disconnected" in text ->
            "Desktop controls are unavailable. Reconnect to continue."
        else -> "That didn’t work on your computer. Try again."
    }
}

internal fun Throwable.isStaleDesktop(): Boolean = message?.contains("desktop state is stale", ignoreCase = true) == true

/** Window arrangements the host re-checks by window address, so a snapshot token only adds false "stale" refusals. */
internal val ADDRESS_CHECKED_ACTIONS = setOf("reorder_window", "move_window_to_workspace", "resize_window", "close_window")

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

    confirmedWorkspaceFeedback(action, before, after)?.let { return it }
    confirmedFocusFeedback(action, before, after)?.let { return it }
    confirmedWindowStateFeedback(action, before, after)?.let { return it }
    confirmedResizeFeedback(action, after)?.let { return it }
    confirmedReorderFeedback(action, before, after)?.let { return it }
    confirmedOperationFeedback(action, after)?.let { return it }

    return CompanionActionFeedback(if (action.type == "remote_key") "Key sent to app" else "Desktop accepted action")
}

private fun confirmedWorkspaceFeedback(
    action: DesktopCompanionAction,
    before: DesktopCompanionSnapshot?,
    after: DesktopCompanionSnapshot,
): CompanionActionFeedback? {
    val semantic = action.semanticTarget()
    val isDirectWorkspace = action.type == "workspace"
    val isAdjacentWorkspace = action.type == "workspace_next" ||
        action.type == "workspace_previous" ||
        action.type == "shortcut" &&
        semantic in setOf("workspace_next", "workspace_previous")
    if (!isDirectWorkspace && !isAdjacentWorkspace) return null

    val active = after.workspaces.firstOrNull { it.active } ?: return null
    val confirmed = if (isDirectWorkspace) {
        active.id.toString() == action.target
    } else {
        before?.workspaces?.firstOrNull { it.active }?.id != active.id
    }
    return confirmed.takeIf { it }?.let { CompanionActionFeedback("Workspace ${active.id} opened") }
}

private fun confirmedFocusFeedback(
    action: DesktopCompanionAction,
    before: DesktopCompanionSnapshot?,
    after: DesktopCompanionSnapshot,
): CompanionActionFeedback? {
    val semantic = action.semanticTarget()
    val isDirectFocus = action.type == "focus_window"
    val isDirectionalFocus = action.type in setOf("focus_left", "focus_right", "focus_up", "focus_down") ||
        action.type == "shortcut" &&
        semantic in setOf("focus_left", "focus_right", "focus_up", "focus_down")
    if (!isDirectFocus && !isDirectionalFocus) return null

    if (isDirectionalFocus) {
        val previousAddress = before?.windows?.firstOrNull { it.focused }?.address ?: return null
        val focused = after.windows.firstOrNull { it.focused } ?: return null
        if (focused.address == previousAddress) return null
        return CompanionActionFeedback("Switched to ${focused.displayLabel()}")
    }

    val target = action.target ?: return null
    val focused = after.windows.firstOrNull { it.address == target && it.focused } ?: return null
    return CompanionActionFeedback("Switched to ${focused.displayLabel()}")
}

private fun confirmedWindowStateFeedback(
    action: DesktopCompanionAction,
    before: DesktopCompanionSnapshot?,
    after: DesktopCompanionSnapshot,
): CompanionActionFeedback? {
    val semantic = action.semanticTarget()
    val state = when {
        action.type == "fullscreen_window" || action.type == "fullscreen" || semantic == "fullscreen" -> "fullscreen"
        action.type == "floating_window" || action.type == "floating" || semantic == "floating" -> "floating"
        else -> return null
    }
    val directTarget = action.type == "fullscreen_window" || action.type == "floating_window"
    val target = if (directTarget) {
        action.target
    } else {
        before?.windows?.firstOrNull { it.focused }?.address
    } ?: return null
    val current = after.windows.firstOrNull { it.address == target } ?: return null
    val previous = before?.windows?.firstOrNull { it.address == target }

    if (state == "floating") {
        val changed = previous != null && previous.floating != current.floating
        if (!changed) return null
        return CompanionActionFeedback(
            "Floating ${if (current.floating) "enabled" else "disabled"} for ${current.displayLabel()}",
        )
    }

    val currentFillsViewport = current.fills(after)
    val previousFillsViewport = before?.let { previous?.fills(it) }
    val changed = currentFillsViewport != previousFillsViewport
    if (!changed || !currentFillsViewport && previousFillsViewport != true) return null
    return CompanionActionFeedback(
        "Fullscreen ${if (currentFillsViewport) "enabled" else "disabled"} for ${current.displayLabel()}",
    )
}

private fun confirmedResizeFeedback(action: DesktopCompanionAction, after: DesktopCompanionSnapshot): CompanionActionFeedback? {
    if (action.type != "resize_window") return null
    val parts = action.target.orEmpty().split('@')
    if (parts.size != 4 || parts[1] != "bottom_right") return null
    val width = parts[2].toIntOrNull()?.takeIf { it > 0 } ?: return null
    val height = parts[3].toIntOrNull()?.takeIf { it > 0 } ?: return null
    val window = after.windows.firstOrNull { it.address == parts[0] } ?: return null
    if (window.width != width || window.height != height) return null
    return CompanionActionFeedback("Resized ${window.displayLabel()} to $width×$height")
}

private fun confirmedReorderFeedback(
    action: DesktopCompanionAction,
    before: DesktopCompanionSnapshot?,
    after: DesktopCompanionSnapshot,
): CompanionActionFeedback? {
    if (action.type != "reorder_window" || before == null) return null
    val parts = action.target.orEmpty().split('@')
    if (parts.size != 3 || parts[2] != "before" && parts[2] != "after") return null
    val sourceBefore = before.windows.firstOrNull { it.address == parts[0] } ?: return null
    val targetBefore = before.windows.firstOrNull { it.address == parts[1] } ?: return null
    val sourceAfter = after.windows.firstOrNull { it.address == parts[0] } ?: return null
    val targetAfter = after.windows.firstOrNull { it.address == parts[1] } ?: return null
    val sourceGeometry = sourceBefore.geometry() ?: return null
    val targetGeometry = targetBefore.geometry() ?: return null
    if (sourceGeometry == targetGeometry ||
        sourceAfter.geometry() != targetGeometry ||
        targetAfter.geometry() != sourceGeometry
    ) {
        return null
    }
    return CompanionActionFeedback("Reordered windows")
}

private fun confirmedOperationFeedback(action: DesktopCompanionAction, after: DesktopCompanionSnapshot): CompanionActionFeedback? {
    if (action.type != "theme" && action.type != "menu_action") return null
    val operation = after.operation ?: return null
    val label = operation.label.trim().takeIf { it.isNotEmpty() } ?: return null
    return when (operation.status.lowercase()) {
        "running", "pending", "started" -> CompanionActionFeedback("$label started")
        "completed", "complete", "succeeded", "success", "applied" -> CompanionActionFeedback("$label completed")
        "failed", "error" -> CompanionActionFeedback("Couldn’t run $label on the other computer")
        else -> null
    }
}

private fun DesktopCompanionAction.semanticTarget(): String? =
    target?.takeIf { type == "shortcut" && it.startsWith("semantic:") }?.removePrefix("semantic:")

private fun DesktopCompanionWindow.displayLabel(): String =
    title.trim().takeIf { it.isNotEmpty() }?.take(80) ?: app.trim().takeIf { it.isNotEmpty() }?.take(80) ?: "window"

private data class WindowGeometry(val x: Int, val y: Int, val width: Int, val height: Int)

private fun DesktopCompanionWindow.geometry(): WindowGeometry? {
    val x = x ?: return null
    val y = y ?: return null
    val width = width ?: return null
    val height = height ?: return null
    if (width <= 0 || height <= 0) return null
    return WindowGeometry(x, y, width, height)
}

private fun DesktopCompanionWindow.fills(snapshot: DesktopCompanionSnapshot): Boolean {
    val viewport = snapshot.workspaceViewport ?: return false
    return geometry() == WindowGeometry(viewport.x, viewport.y, viewport.width, viewport.height)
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
