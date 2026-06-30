package com.luminaflex.ui.viewmodel.session

import com.luminaflex.domain.model.ConnectionStatus
import com.luminaflex.engine.rust.RustEngineBridge
import com.luminaflex.ui.viewmodel.SessionSideEffect
import com.luminaflex.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import org.orbitmvi.orbit.ContainerHost

/**
 * TCP tunnel management (list/open/close + sheet visibility), extracted from
 * [com.luminaflex.ui.viewmodel.SessionViewModel]. The VM remains the single
 * Orbit source of truth for [SessionUiState]; this controller mutates it
 * through the shared [ContainerHost] and exposes its slice as [state].
 */
class SessionTunnelController(
    private val host: ContainerHost<SessionUiState, SessionSideEffect>,
    scope: CoroutineScope,
    private val rustBridge: RustEngineBridge,
) {
    /** The tunnel-sheet slice of [SessionUiState]. */
    data class Slice(
        val tunnelSheetVisible: Boolean,
        val tunnels: List<String>,
    )

    private val uiState: StateFlow<SessionUiState> = host.container.stateFlow

    val state: StateFlow<Slice> = uiState
        .map { it.toSlice() }
        .stateIn(scope, SharingStarted.Eagerly, uiState.value.toSlice())

    private fun SessionUiState.toSlice() = Slice(
        tunnelSheetVisible = tunnelSheetVisible,
        tunnels = tunnels,
    )

    fun toggleTunnelSheet() = host.intent {
        val visible = !state.tunnelSheetVisible
        reduce { state.copy(tunnelSheetVisible = visible) }
        if (visible && state.connectionStatus == ConnectionStatus.CONNECTED) refreshTunnels()
    }

    fun refreshTunnels() = host.intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED) return@intent
        val active = runCatching { rustBridge.tcpTunnelList() }.getOrDefault(emptyList())
        reduce { state.copy(tunnels = active) }
    }

    fun openTunnel(localPort: Int) = host.intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED) return@intent
        runCatching { rustBridge.tcpTunnelOpen(localPort) }
        refreshTunnels()
    }

    fun closeTunnel(tunnelId: String) = host.intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED) return@intent
        runCatching { rustBridge.tcpTunnelClose(tunnelId) }
        refreshTunnels()
    }
}
