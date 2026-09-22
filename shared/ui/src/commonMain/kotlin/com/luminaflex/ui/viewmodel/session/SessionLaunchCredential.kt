package com.luminaflex.ui.viewmodel.session

import com.luminaflex.connectivity.rdp.isRdpSession
import com.luminaflex.connectivity.vnc.isVncSession
import com.luminaflex.domain.model.ConnectionProfile
import com.luminaflex.domain.model.VncAuthMode

internal enum class SessionCredentialKind { VNC, RDP }

internal fun requiredSessionCredential(
    profile: ConnectionProfile,
    hostId: String,
    vncPassword: String?,
    rdpPassword: String?,
): SessionCredentialKind? = when {
    isVncSession(profile, hostId) -> if (profile.vncAuthMode != VncAuthMode.NONE &&
        vncPassword.isNullOrBlank()
    ) {
        SessionCredentialKind.VNC
    } else {
        null
    }
    isRdpSession(profile, hostId) -> if (rdpPassword.isNullOrBlank()) SessionCredentialKind.RDP else null
    else -> null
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
