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
 */
@Serializable
data class SessionPermissions(
    val canInput: Boolean = true,
    val canFileTransfer: Boolean = true,
    val canClipboard: Boolean = true,
    val canTunnel: Boolean = false,
    val canChat: Boolean = true,
    val watchOnly: Boolean = false,
) {
    companion object {
        /** Full-control profile (the default). */
        val FullControl = SessionPermissions()

        /**
         * Watch-only preset: view the stream with no input, file transfer, or
         * clipboard sync. Chat and tunneling remain at their defaults (chat on,
         * tunnel off).
         */
        val WatchOnly = SessionPermissions(
            canInput = false,
            canFileTransfer = false,
            canClipboard = false,
            watchOnly = true,
        )
    }
}
