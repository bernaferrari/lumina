package com.lumina.ui.viewmodel.session

import com.lumina.connectivity.rdp.isRdpSession
import com.lumina.connectivity.vnc.isVncSession
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.VncAuthMode

internal enum class SessionCredentialKind { VNC, RDP }

internal suspend fun requiredSessionCredential(
    profile: ConnectionProfile,
    hostId: String,
    readPassword: suspend (SessionCredentialKind) -> String?,
): SessionCredentialKind? {
    val kind = when {
        isVncSession(profile, hostId) -> if (profile.vncAuthMode == VncAuthMode.NONE) {
            return null
        } else {
            SessionCredentialKind.VNC
        }
        isRdpSession(profile, hostId) -> SessionCredentialKind.RDP
        else -> return null
    }
    // Native/Sunshine sessions own their authentication after launch. An
    // unrelated vault row must not stop them before their engine is selected.
    return if (readPassword(kind).isNullOrBlank()) kind else null
}

/** In-memory, one-use launch handoff. Never place this in routes, saved state, or logs. */
class SessionLaunchCredential(profile: ConnectionProfile, password: String, val hostId: String) {
    private var value: Value? = Value(profile, password)
    internal class Value(val profile: ConnectionProfile, val password: String)
    internal fun consume(expectedHostId: String): Value? {
        val pending = value
        value = null
        return pending.takeIf { hostId == expectedHostId }
    }
}
