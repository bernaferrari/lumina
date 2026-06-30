package com.luminaflex.domain.security

/**
 * Outcome of a [SessionPermissionPolicy] check: the action is either allowed, or
 * denied with a human-readable reason the UI can surface to the viewer.
 */
sealed interface PermissionDecision {
    data object Allow : PermissionDecision

    data class Deny(val reason: String) : PermissionDecision
}

/**
 * Pure, side-effect-free enforcement of a [SessionPermissions] profile.
 *
 * The viewer calls these (from its input / IO dispatch helpers) before sending
 * input, file transfers, or clipboard sync so a watch-only or restricted viewer
 * never emits disallowed traffic. Fail-closed: any unset flag denies its action.
 *
 * Enforcement is viewer-side only; the host is the source of truth in the future.
 */
object SessionPermissionPolicy {
    fun checkInput(permissions: SessionPermissions): PermissionDecision =
        if (permissions.canInput || permissions.isDynamicallyGranted(PermissionActions.INPUT)) {
            PermissionDecision.Allow
        } else {
            PermissionDecision.Deny("Input is disabled (watch only)")
        }

    fun checkFileTransfer(permissions: SessionPermissions): PermissionDecision =
        if (permissions.canFileTransfer || permissions.isDynamicallyGranted(PermissionActions.FILE_TRANSFER)) {
            PermissionDecision.Allow
        } else {
            PermissionDecision.Deny("File transfer is disabled")
        }

    fun checkClipboard(permissions: SessionPermissions): PermissionDecision =
        if (permissions.canClipboard || permissions.isDynamicallyGranted(PermissionActions.CLIPBOARD)) {
            PermissionDecision.Allow
        } else {
            PermissionDecision.Deny("Clipboard sync is disabled")
        }

    fun checkTunnel(permissions: SessionPermissions): PermissionDecision =
        if (permissions.canTunnel || permissions.isDynamicallyGranted(PermissionActions.TUNNEL)) {
            PermissionDecision.Allow
        } else {
            PermissionDecision.Deny("Tunneling is disabled")
        }

    fun checkChat(permissions: SessionPermissions): PermissionDecision =
        if (permissions.canChat || permissions.isDynamicallyGranted(PermissionActions.CHAT)) {
            PermissionDecision.Allow
        } else {
            PermissionDecision.Deny("Chat is disabled")
        }

    fun checkPowerAction(permissions: SessionPermissions): PermissionDecision =
        if (permissions.allowPowerActions) {
            PermissionDecision.Allow
        } else {
            PermissionDecision.Deny("Remote power actions are disabled")
        }
}

/** Convenience: `true` only when [SessionPermissionPolicy.checkInput] allows. */
fun SessionPermissions.allowsInput(): Boolean =
    SessionPermissionPolicy.checkInput(this) is PermissionDecision.Allow

/** Convenience: `true` only when [SessionPermissionPolicy.checkFileTransfer] allows. */
fun SessionPermissions.allowsFileTransfer(): Boolean =
    SessionPermissionPolicy.checkFileTransfer(this) is PermissionDecision.Allow

/** Convenience: `true` only when [SessionPermissionPolicy.checkClipboard] allows. */
fun SessionPermissions.allowsClipboard(): Boolean =
    SessionPermissionPolicy.checkClipboard(this) is PermissionDecision.Allow

/** Convenience: `true` only when [SessionPermissionPolicy.checkPowerAction] allows. */
fun SessionPermissions.allowsPowerActions(): Boolean =
    SessionPermissionPolicy.checkPowerAction(this) is PermissionDecision.Allow
