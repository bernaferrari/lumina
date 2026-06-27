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
        if (permissions.canInput) {
            PermissionDecision.Allow
        } else {
            PermissionDecision.Deny("Input is disabled (watch only)")
        }

    fun checkFileTransfer(permissions: SessionPermissions): PermissionDecision =
        if (permissions.canFileTransfer) {
            PermissionDecision.Allow
        } else {
            PermissionDecision.Deny("File transfer is disabled")
        }

    fun checkClipboard(permissions: SessionPermissions): PermissionDecision =
        if (permissions.canClipboard) {
            PermissionDecision.Allow
        } else {
            PermissionDecision.Deny("Clipboard sync is disabled")
        }

    fun checkTunnel(permissions: SessionPermissions): PermissionDecision =
        if (permissions.canTunnel) {
            PermissionDecision.Allow
        } else {
            PermissionDecision.Deny("Tunneling is disabled")
        }

    fun checkChat(permissions: SessionPermissions): PermissionDecision =
        if (permissions.canChat) {
            PermissionDecision.Allow
        } else {
            PermissionDecision.Deny("Chat is disabled")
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
