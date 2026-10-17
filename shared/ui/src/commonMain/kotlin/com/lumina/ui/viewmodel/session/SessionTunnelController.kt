package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.security.PermissionDecision
import com.lumina.domain.security.SessionPermissionPolicy
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CancellationException
import org.orbitmvi.orbit.OrbitContainerHost
import org.orbitmvi.orbit.syntax.Syntax

/**
 * TCP tunnel management (list/open/close + sheet visibility), extracted from
 * [com.lumina.ui.viewmodel.SessionViewModel]. The VM remains the single
 * Orbit source of truth for [SessionUiState]; this controller mutates it
 * through the shared [OrbitContainerHost]; the view model exposes the slice as its own flow.
 */
class SessionTunnelController(
    private val host: OrbitContainerHost<SessionUiState, SessionUiState, SessionSideEffect>,
    private val engineProvider: () -> ProtocolEngine?,
) {

    fun toggleTunnelSheet() = host.intent {
        if (state.connection.browserScreenViewOnly) return@intent
        val permission = SessionPermissionPolicy.checkTunnel(state.input.permissions)
        if (!state.tools.tunnelSheetVisible && permission is PermissionDecision.Deny) {
            postSideEffect(SessionSideEffect.ShowToast(permission.reason))
            return@intent
        }
        val visible = !state.tools.tunnelSheetVisible
        reduce {
            state.copy(
                tools = state.tools.copy(
                    tunnelSheetVisible = visible,
                ),
            )
        }
        if (visible && state.connection.connectionStatus == ConnectionStatus.CONNECTED) loadTunnels()
    }

    fun refreshTunnels() = host.intent {
        if (state.connection.browserScreenViewOnly) return@intent
        if (state.connection.connectionStatus == ConnectionStatus.CONNECTED) loadTunnels()
    }

    private suspend fun Syntax<SessionUiState, SessionSideEffect>.loadTunnels() {
        val permission = SessionPermissionPolicy.checkTunnel(state.input.permissions)
        if (permission is PermissionDecision.Deny) {
            postSideEffect(SessionSideEffect.ShowToast(permission.reason))
            return
        }
        val engine = engineProvider()?.takeIf { it.isConnected } ?: return
        val owner = SessionEngineOwner(engine, state.connection.hostId)
        try {
            val active = engine.listTcpTunnels().getOrThrow()
            if (owner.isCurrent(engineProvider(), state.connection.hostId)) {
                reduce {
                    state.copy(
                        tools = state.tools.copy(
                            tunnels = active,
                        ),
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (!owner.isCurrent(engineProvider(), state.connection.hostId)) return
            postSideEffect(SessionSideEffect.ShowToast("Couldn’t load tunnels. Try again."))
        }
    }

    fun openTunnel(localPort: Int) = host.intent {
        if (state.connection.browserScreenViewOnly) return@intent
        if (state.connection.connectionStatus != ConnectionStatus.CONNECTED) return@intent
        val permission = SessionPermissionPolicy.checkTunnel(state.input.permissions)
        if (permission is PermissionDecision.Deny) {
            postSideEffect(SessionSideEffect.ShowToast(permission.reason))
            return@intent
        }
        val engine = engineProvider()?.takeIf { it.isConnected } ?: return@intent
        val owner = SessionEngineOwner(engine, state.connection.hostId)
        try {
            engine.openTcpTunnel(localPort).getOrThrow()
            if (!owner.isCurrent(engineProvider(), state.connection.hostId)) return@intent
            loadTunnels()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (!owner.isCurrent(engineProvider(), state.connection.hostId)) return@intent
            postSideEffect(SessionSideEffect.ShowToast("Couldn’t open tunnel. Check the port and try again."))
        }
    }

    fun closeTunnel(tunnelId: String) = host.intent {
        if (state.connection.browserScreenViewOnly) return@intent
        if (state.connection.connectionStatus != ConnectionStatus.CONNECTED) return@intent
        val permission = SessionPermissionPolicy.checkTunnel(state.input.permissions)
        if (permission is PermissionDecision.Deny) {
            postSideEffect(SessionSideEffect.ShowToast(permission.reason))
            return@intent
        }
        val engine = engineProvider()?.takeIf { it.isConnected } ?: return@intent
        val owner = SessionEngineOwner(engine, state.connection.hostId)
        try {
            engine.closeTcpTunnel(tunnelId).getOrThrow()
            if (!owner.isCurrent(engineProvider(), state.connection.hostId)) return@intent
            loadTunnels()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (!owner.isCurrent(engineProvider(), state.connection.hostId)) return@intent
            postSideEffect(SessionSideEffect.ShowToast("Couldn’t close tunnel. Try again."))
        }
    }
}
