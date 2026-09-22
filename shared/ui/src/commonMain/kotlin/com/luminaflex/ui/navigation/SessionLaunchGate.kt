package com.luminaflex.ui.navigation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.luminaflex.domain.model.ConnectionProfile
import com.luminaflex.ui.viewmodel.session.SessionCredentialKind

internal class PendingSessionLaunch(
    val hostId: String,
    val companionMode: Boolean,
    val profile: ConnectionProfile,
    val kind: SessionCredentialKind,
)

/** Keeps preflight distinct from navigation; stale or duplicate submits cannot open a session. */
internal class SessionLaunchGate {
    private var resolving = false
    var pending: PendingSessionLaunch? by mutableStateOf(null)
        private set

    fun begin(): Boolean {
        if (resolving || pending != null) return false
        resolving = true
        return true
    }
    fun finishResolving() {
        resolving = false
    }
    fun offer(request: PendingSessionLaunch) {
        pending = request
    }
    fun cancel() {
        pending = null
    }
    fun take(request: PendingSessionLaunch): Boolean {
        if (pending !== request) return false
        pending = null
        return true
    }
}
