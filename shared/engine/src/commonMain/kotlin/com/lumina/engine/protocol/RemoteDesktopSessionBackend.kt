package com.lumina.engine.protocol

import com.lumina.domain.model.NegotiatedSession

/** Native session operations used by the RDP/VNC pumps; retry policy remains in the real engines. */
internal interface RemoteDesktopSessionBackend {
    suspend fun open(session: NegotiatedSession)

    suspend fun poll(): VideoFrame?

    suspend fun close()
}
