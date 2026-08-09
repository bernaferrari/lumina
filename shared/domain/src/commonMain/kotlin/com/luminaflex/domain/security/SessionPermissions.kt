package com.luminaflex.domain.security

import kotlinx.serialization.Serializable

/**
 * Viewer-side permission profile for an active session. The viewer holds its own
 * profile and enforces it locally (via [SessionPermissionPolicy]) before
 * dispatching input, file transfers, clipboard sync, tunnels, or chat to the
 * host. Defaults grant full control.
 *
 * Enforcement is viewer-side only for now; the host will become the source of
 * truth once the session handshake negotiates an agreed profile.
 *
 * @property canInput send mouse / keyboard / touch input to the host.
 * @property canFileTransfer upload and download files through the remote finder.
 * @property canClipboard push the local clipboard (text or image) to the host.
 * @property canTunnel open TCP / SSH tunnels through the session (off by default).
 * @property canChat send in-session chat messages.
 * @property watchOnly convenience flag marking a view-only stream. The watch-only
 *           preset also disables input, file transfer, and clipboard.
 * @property allowPowerActions trigger remote power actions (reboot / shutdown /
 *           lock / logoff) on the host. Off by default (fail-closed); granted by
 *           the [FullControl] preset. The host still gates execution behind its
 *           `--allow-power-actions` flag, so this is a viewer-side UI gate.
 */
@Serializable
data class SessionPermissions(
    val canInput: Boolean = true,
    val canFileTransfer: Boolean = true,
    val canClipboard: Boolean = true,
    val canTunnel: Boolean = false,
    val canChat: Boolean = true,
    val watchOnly: Boolean = false,
    val allowPowerActions: Boolean = false,
    /** Actions the host granted "always" for this session through the interactive
     * permission flow (e.g. [PermissionActions.FILE_TRANSFER]). Supersedes a
     * denying profile flag for the remainder of the session. */
    val dynamicGrants: Set<String> = emptySet(),
) {
    /** True when [action] was granted for the rest of this session. */
    fun isDynamicallyGranted(action: String): Boolean = action in dynamicGrants

    /** Return a copy reflecting a just-granted permission. A one-time grant does
     * not persist (the caller retries next time); an "always" grant is recorded. */
    fun withGrant(action: String, always: Boolean): SessionPermissions = if (always) copy(dynamicGrants = dynamicGrants + action) else this

    companion object {
        /** Full-control profile (the default). */
        val FullControl = SessionPermissions(allowPowerActions = true)

        /**
         * Watch-only preset: view the stream with no input, file transfer, or
         * clipboard sync. Chat and tunneling remain at their defaults (chat on,
         * tunnel off).
         */
        val WatchOnly =
            SessionPermissions(
                canInput = false,
                canFileTransfer = false,
                canClipboard = false,
                watchOnly = true,
            )
    }
}

/** Machine-readable keys for actions the interactive permission flow can elevate.
 * These mirror the Rust `MSG_PERMISSION_REQUEST` action strings. */
object PermissionActions {
    const val INPUT = "input"
    const val FILE_TRANSFER = "file_transfer"
    const val CLIPBOARD = "clipboard"
    const val TUNNEL = "tunnel"
    const val CHAT = "chat"
}
