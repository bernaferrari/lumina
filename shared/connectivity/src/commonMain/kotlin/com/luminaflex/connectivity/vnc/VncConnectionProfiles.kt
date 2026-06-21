package com.luminaflex.connectivity.vnc

import com.luminaflex.domain.model.ConnectionProfile
import com.luminaflex.domain.model.TransportType
import com.luminaflex.domain.model.VncAuthMode

fun connectionProfileForHost(
    hostId: String,
    displayName: String = hostId,
    saved: ConnectionProfile? = null,
): ConnectionProfile {
    if (saved != null && saved.hostId == hostId) {
        return saved.copy(name = displayName.ifBlank { saved.name })
    }
    val vnc = isVncHostId(hostId)
    return ConnectionProfile(
        id = if (vnc) "vnc_$hostId" else "host_$hostId",
        name = displayName,
        hostId = hostId,
        preferredTransport = if (vnc) TransportType.VNC else TransportType.QUIC,
        vncPort = resolveVncPort(
            ConnectionProfile(
                id = "tmp",
                name = displayName,
                hostId = hostId,
                preferredTransport = if (vnc) TransportType.VNC else TransportType.QUIC,
            ),
            hostId,
        ),
        vncAuthMode = if (vnc) VncAuthMode.AUTO else VncAuthMode.AUTO,
    )
}