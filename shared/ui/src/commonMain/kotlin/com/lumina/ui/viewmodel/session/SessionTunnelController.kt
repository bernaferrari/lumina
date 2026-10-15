package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.security.PermissionDecision
import com.lumina.domain.security.SessionPermissionPolicy
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import org.orbitmvi.orbit.OrbitContainerHost
import org.orbitmvi.orbit.syntax.Syntax

/**
 * TCP tunnel management (list/open/close + sheet visibility), extracted from
 * [com.lumina.ui.viewmodel.SessionViewModel]. The VM remains the single
 * Orbit source of truth for [SessionUiState]; this controller mutates it
 * through the shared [OrbitContainerHost] and exposes its slice as [state].
 */
class SessionTunnelController(
    private val host: OrbitContainerHost<SessionUiState, SessionUiState, SessionSideEffect>,
    scope: CoroutineScope,
    private val engineProvider: () -> ProtocolEngine?,
) {
    /** The tunnel-sheet slice of [SessionUiState]. */
    data class Slice(val tunnelSheetVisible: Boolean, val tunnels: List<String>)

    private val uiState: StateFlow<SessionUiState> = host.container.stateFlow

    val state: StateFlow<Slice> =
        uiState
            .map { it.toSlice() }
            .stateIn(scope, SharingStarted.Eagerly, uiState.value.toSlice())

    private fun SessionUiState.toSlice() = Slice(
        tunnelSheetVisible = tunnelSheetVisible,
        tunnels = tunnels,
    )

    fun toggleTunnelSheet() = host.intent {
        if (state.browserScreenViewOnly) return@intent
        val permission = SessionPermissionPolicy.checkTunnel(state.permissions)
        if (!state.tunnelSheetVisible && permission is PermissionDecision.Deny) {
            postSideEffect(SessionSideEffect.ShowToast(permission.reason))
            return@intent
        }
        val visible = !state.tunnelSheetVisible
        reduce { state.copy(tunnelSheetVisible = visible) }
        if (visible && state.connectionStatus == ConnectionStatus.CONNECTED) loadTunnels()
    }

    fun refreshTunnels() = host.intent {
        if (state.browserScreenViewOnly) return@intent
        if (state.connectionStatus == ConnectionStatus.CONNECTED) loadTunnels()
    }

    private suspend fun Syntax<SessionUiState, SessionSideEffect>.loadTunnels() {
        val permission = SessionPermissionPolicy.checkTunnel(state.permissions)
        if (permission is PermissionDecision.Deny) {
            postSideEffect(SessionSideEffect.ShowToast(permission.reason))
            return
        }
        val engine = engineProvider()?.takeIf { it.isConnected } ?: return
        val owner = SessionEngineOwner(engine, state.hostId)
        try {
            val active = engine.listTcpTunnels().getOrThrow()
            if (owner.isCurrent(engineProvider(), state.hostId)) reduce { state.copy(tunnels = active) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (!owner.isCurrent(engineProvider(), state.hostId)) return
            postSideEffect(SessionSideEffect.ShowToast("Couldn’t load tunnels. Try again."))
        }
    }

    fun openTunnel(localPort: Int) = host.intent {
        if (state.browserScreenViewOnly) return@intent
        if (state.connectionStatus != ConnectionStatus.CONNECTED) return@intent
        val permission = SessionPermissionPolicy.checkTunnel(state.permissions)
        if (permission is PermissionDecision.Deny) {
            postSideEffect(SessionSideEffect.ShowToast(permission.reason))
            return@intent
        }
        val engine = engineProvider()?.takeIf { it.isConnected } ?: return@intent
        val owner = SessionEngineOwner(engine, state.hostId)
        try {
            engine.openTcpTunnel(localPort).getOrThrow()
            if (!owner.isCurrent(engineProvider(), state.hostId)) return@intent
            loadTunnels()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (!owner.isCurrent(engineProvider(), state.hostId)) return@intent
            postSideEffect(SessionSideEffect.ShowToast("Couldn’t open tunnel. Check the port and try again."))
        }
    }

    fun closeTunnel(tunnelId: String) = host.intent {
        if (state.browserScreenViewOnly) return@intent
        if (state.connectionStatus != ConnectionStatus.CONNECTED) return@intent
        val permission = SessionPermissionPolicy.checkTunnel(state.permissions)
        if (permission is PermissionDecision.Deny) {
            postSideEffect(SessionSideEffect.ShowToast(permission.reason))
            return@intent
        }
        val engine = engineProvider()?.takeIf { it.isConnected } ?: return@intent
        val owner = SessionEngineOwner(engine, state.hostId)
        try {
            engine.closeTcpTunnel(tunnelId).getOrThrow()
            if (!owner.isCurrent(engineProvider(), state.hostId)) return@intent
            loadTunnels()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (!owner.isCurrent(engineProvider(), state.hostId)) return@intent
            postSideEffect(SessionSideEffect.ShowToast("Couldn’t close tunnel. Try again."))
        }
    }
}
