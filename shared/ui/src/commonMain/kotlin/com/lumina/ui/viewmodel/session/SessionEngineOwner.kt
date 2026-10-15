package com.lumina.ui.viewmodel.session

import com.lumina.engine.protocol.ProtocolEngine

/** Captured before suspending: late results belong only to this connection and computer. */
internal class SessionEngineOwner(val engine: ProtocolEngine, private val hostId: String) {
    private val generation = engine.sessionGeneration
    fun isCurrent(current: ProtocolEngine?, currentHostId: String): Boolean =
        engine === current && engine.isConnected && generation == engine.sessionGeneration && hostId == currentHostId
}
