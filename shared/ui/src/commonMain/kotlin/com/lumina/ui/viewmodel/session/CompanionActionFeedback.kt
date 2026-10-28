package com.lumina.ui.viewmodel.session

import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.DesktopCompanionWindow
import com.lumina.engine.protocol.ProtocolOperationFailure
import com.lumina.engine.protocol.ProtocolOperationFailureKind
import com.lumina.engine.rust.ConnectionFailureKind
import com.lumina.engine.rust.RustBridgeErrorMapping
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_action_disabled_in_sharing
import com.lumina.ui.res.msg_app_launch_requested
import com.lumina.ui.res.msg_app_open_requested
import com.lumina.ui.res.msg_completed
import com.lumina.ui.res.msg_couldn_t_run_on_the_other
import com.lumina.ui.res.msg_default_agent_change_not_allowed
import com.lumina.ui.res.msg_desktop_accepted_action
import com.lumina.ui.res.msg_desktop_controls_are_unavailable_reconnect_to
import com.lumina.ui.res.msg_desktop_controls_aren_t_available_on
import com.lumina.ui.res.msg_floating_disabled_for
import com.lumina.ui.res.msg_floating_enabled_for
import com.lumina.ui.res.msg_fullscreen_disabled_for
import com.lumina.ui.res.msg_fullscreen_enabled_for
import com.lumina.ui.res.msg_installation_not_allowed
import com.lumina.ui.res.msg_key_sent_to_app
import com.lumina.ui.res.msg_moved_to_workspace
import com.lumina.ui.res.msg_reordered_windows
import com.lumina.ui.res.msg_resized_to
import com.lumina.ui.res.msg_started
import com.lumina.ui.res.msg_switched_to
import com.lumina.ui.res.msg_that_didn_t_work_on_your
import com.lumina.ui.res.msg_that_didn_t_work_try_again
import com.lumina.ui.res.msg_the_app_or_command_could_not
import com.lumina.ui.res.msg_the_computer_did_not_finish_this
import com.lumina.ui.res.msg_the_connection_was_interrupted_reconnect_to
import com.lumina.ui.res.msg_the_desktop_changed_just_then
import com.lumina.ui.res.msg_this_desktop_action_could_not_be
import com.lumina.ui.res.msg_this_device_isn_t_allowed_to
import com.lumina.ui.res.msg_workspace_opened
import com.lumina.ui.res.msg_workspace_switch_failed
import com.lumina.ui.res.msg_your_computer_took_too_long_to
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText

/**
 * What a desktop action did, for the session to say. [navigation] marks a focus or workspace
 * switch: the picture already shows it, so the video overlay does not repeat it.
 */
data class CompanionActionFeedback(
    val message: UiText,
    val undo: DesktopCompanionAction? = null,
    val failed: Boolean = false,
    val navigation: Boolean = false,
    /** A host-accepted app launch returns the person to the remote desktop. */
    val dismissMenu: Boolean = false,
    val pending: Boolean = false,
)

internal data class CompanionActionFailure(val feedback: CompanionActionFeedback, val availabilityError: UiText?)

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
        !connectionAvailable -> uiText(Res.string.msg_the_connection_was_interrupted_reconnect_to)
        connectionKind != null && unavailable -> uiText(Res.string.msg_desktop_controls_are_unavailable_reconnect_to)
        // A host command deadline does not mean its input or video connection failed.
        operationKind in setOf(ProtocolOperationFailureKind.FAILED, ProtocolOperationFailureKind.UNAVAILABLE) &&
            RustBridgeErrorMapping.classify(error) == ConnectionFailureKind.Timeout ->
            uiText(Res.string.msg_the_computer_did_not_finish_this)
        // The host refuses an action aimed at a desktop that changed since it was shown.
        // The session refreshes on its own, so say what happened and what to do.
        error.isStaleDesktop() -> STALE_DESKTOP_MESSAGE
        action.type in setOf("workspace", "workspace_next", "workspace_previous") &&
            operationKind != ProtocolOperationFailureKind.DENIED -> uiText(Res.string.msg_workspace_switch_failed)
        operationKind == ProtocolOperationFailureKind.DENIED &&
            action.type == "menu_action" &&
            action.target?.startsWith("install.") == true -> uiText(Res.string.msg_installation_not_allowed)
        operationKind == ProtocolOperationFailureKind.DENIED &&
            action.type == "menu_action" &&
            action.target?.startsWith("setup.default.agent.") == true ->
            uiText(Res.string.msg_default_agent_change_not_allowed)
        operationKind != null -> friendlyCompanionError(error.message)
        action.type == "menu_action" -> uiText(Res.string.msg_the_app_or_command_could_not)
        else -> uiText(Res.string.msg_this_desktop_action_could_not_be)
    }
    return CompanionActionFailure(CompanionActionFeedback(message, failed = true), message.takeIf { unavailable })
}

internal val STALE_DESKTOP_MESSAGE: UiText = uiText(Res.string.msg_the_desktop_changed_just_then)

/**
 * What a desktop-controls failure means, in words a person can act on. The host's own
 * messages are written for logs ("companion request timed out; timed out waiting on
 * channel"), so they never reach the screen as they are.
 */
internal fun friendlyCompanionError(raw: String?): UiText {
    val text = raw.orEmpty().lowercase()
    return when {
        text.isBlank() -> uiText(Res.string.msg_that_didn_t_work_try_again)
        "stale" in text -> STALE_DESKTOP_MESSAGE
        "timed out" in text || "timeout" in text -> uiText(Res.string.msg_your_computer_took_too_long_to)
        "does not allow this" in text || "disabled on this computer" in text -> uiText(Res.string.msg_action_disabled_in_sharing)
        "not granted" in text -> uiText(Res.string.msg_this_device_isn_t_allowed_to)
        "permission" in text || "not allowed" in text || "denied" in text ->
            uiText(Res.string.msg_this_device_isn_t_allowed_to)
        "hyprland" in text || "unsupported" in text || "not supported" in text ->
            uiText(Res.string.msg_desktop_controls_aren_t_available_on)
        "unavailable" in text || "closed" in text || "disconnected" in text ->
            uiText(Res.string.msg_desktop_controls_are_unavailable_reconnect_to)
        else -> uiText(Res.string.msg_that_didn_t_work_on_your)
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
            return CompanionActionFeedback(uiText(Res.string.msg_moved_to_workspace, destination), undo)
        }
    }

    confirmedWorkspaceFeedback(action, before, after)?.let { return it }
    confirmedFocusFeedback(action, before, after)?.let { return it }
    confirmedWindowStateFeedback(action, before, after)?.let { return it }
    confirmedResizeFeedback(action, after)?.let { return it }
    confirmedReorderFeedback(action, before, after)?.let { return it }
    confirmedOperationFeedback(action, before, after)?.let { return it }

    return CompanionActionFeedback(
        if (action.type ==
            "remote_key"
        ) {
            uiText(Res.string.msg_key_sent_to_app)
        } else {
            uiText(Res.string.msg_desktop_accepted_action)
        },
    )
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
    return confirmed.takeIf { it }?.let { CompanionActionFeedback(uiText(Res.string.msg_workspace_opened, active.id), navigation = true) }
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
        return CompanionActionFeedback(uiText(Res.string.msg_switched_to, focused.displayLabel()), navigation = true)
    }

    val target = action.target ?: return null
    val focused = after.windows.firstOrNull { it.address == target && it.focused } ?: return null
    return CompanionActionFeedback(uiText(Res.string.msg_switched_to, focused.displayLabel()), navigation = true)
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
            uiText(
                if (current.floating) Res.string.msg_floating_enabled_for else Res.string.msg_floating_disabled_for,
                current.displayLabel(),
            ),
        )
    }

    val currentFillsViewport = current.fills(after)
    val previousFillsViewport = before?.let { previous?.fills(it) }
    val changed = currentFillsViewport != previousFillsViewport
    if (!changed || !currentFillsViewport && previousFillsViewport != true) return null
    return CompanionActionFeedback(
        uiText(
            if (currentFillsViewport) Res.string.msg_fullscreen_enabled_for else Res.string.msg_fullscreen_disabled_for,
            current.displayLabel(),
        ),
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
    return CompanionActionFeedback(uiText(Res.string.msg_resized_to, window.displayLabel(), width, height))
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
    return CompanionActionFeedback(uiText(Res.string.msg_reordered_windows))
}

private fun confirmedOperationFeedback(
    action: DesktopCompanionAction,
    before: DesktopCompanionSnapshot?,
    after: DesktopCompanionSnapshot,
): CompanionActionFeedback? {
    if (action.type != "theme" && action.type != "menu_action") return null
    val operation = after.operation ?: return null
    if (operation.actionId != null && operation.actionId != action.actionId) return null
    // A legacy host cannot prove that an unchanged operation belongs to this tap.
    if (operation.actionId == null && operation == before?.operation) return null
    val label = operation.label.trim().takeIf { it.isNotEmpty() } ?: return null
    if (action.type == "menu_action" && label == "Launch app") {
        val app = after.menu.firstOrNull { it.action?.target == action.target && it.action?.type == action.type }
            ?.label?.trim()?.takeIf { it.isNotEmpty() }
        return when (operation.status.lowercase()) {
            // Launcher acceptance is not proof that a window has appeared. Do not
            // leave a progress message alive for the lifetime of the application.
            "running", "pending", "started", "completed", "complete", "succeeded", "success", "applied" -> CompanionActionFeedback(
                app?.let { uiText(Res.string.msg_app_open_requested, it) } ?: uiText(Res.string.msg_app_launch_requested),
                dismissMenu = true,
            )
            "failed", "error" -> CompanionActionFeedback(uiText(Res.string.msg_couldn_t_run_on_the_other, app ?: label), failed = true)
            else -> null
        }
    }
    return when (operation.status.lowercase()) {
        "running", "pending", "started" -> CompanionActionFeedback(uiText(Res.string.msg_started, label))
        "completed", "complete", "succeeded", "success", "applied" -> CompanionActionFeedback(uiText(Res.string.msg_completed, label))
        "failed", "error" -> CompanionActionFeedback(uiText(Res.string.msg_couldn_t_run_on_the_other, label), failed = true)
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
