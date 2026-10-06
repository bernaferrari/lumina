package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.RemoteDisplay
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.ui.res.Res
import com.lumina.ui.res.session_display_switch_failed
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import org.jetbrains.compose.resources.getString
import org.orbitmvi.orbit.OrbitContainerHost
import org.orbitmvi.orbit.syntax.Syntax

/**
 * Remote display selection (picker sheet + select/cycle), extracted from
 * [com.lumina.ui.viewmodel.SessionViewModel]. The VM remains the single
 * Orbit source of truth for [SessionUiState]; this controller mutates it
 * through the shared [OrbitContainerHost] and exposes its slice as [state].
 */
class SessionDisplayController(
    private val host: OrbitContainerHost<SessionUiState, SessionUiState, SessionSideEffect>,
    scope: CoroutineScope,
    private val engineProvider: () -> ProtocolEngine?,
) {
    /** The display-picker slice of [SessionUiState]. */
    data class Slice(val displayPickerVisible: Boolean, val selectedDisplayIndex: Int, val displays: List<RemoteDisplay>)

    private val uiState: StateFlow<SessionUiState> = host.container.stateFlow

    val state: StateFlow<Slice> =
        uiState
            .map { it.toSlice() }
            .stateIn(scope, SharingStarted.Eagerly, uiState.value.toSlice())

    private fun SessionUiState.toSlice() = Slice(
        displayPickerVisible = displayPickerVisible,
        selectedDisplayIndex = selectedDisplayIndex,
        displays = displays,
    )

    fun showDisplayPicker() = host.intent {
        if (state.displays.size <= 1) return@intent
        reduce { state.copy(displayPickerVisible = true) }
    }

    fun dismissDisplayPicker() = host.intent {
        reduce { state.copy(displayPickerVisible = false) }
    }

    fun selectDisplay(index: Int) = host.intent {
        val display = state.displays.find { it.index == index } ?: return@intent
        switchDisplay(display, closePicker = true)
    }

    fun cycleDisplay() = host.intent {
        val displays = state.displays
        if (displays.isEmpty()) return@intent
        if (displays.size > 2) {
            reduce { state.copy(displayPickerVisible = true) }
            return@intent
        }
        val currentIndex = displays.indexOfFirst { it.index == state.selectedDisplayIndex }.coerceAtLeast(0)
        val next = displays[(currentIndex + 1) % displays.size]
        switchDisplay(next, closePicker = false)
    }

    private suspend fun Syntax<SessionUiState, SessionSideEffect>.switchDisplay(display: RemoteDisplay, closePicker: Boolean) {
        val engine = engineProvider()
        val hostId = state.hostId
        val generation = engine?.sessionGeneration
        val accepted = if (engine == null) {
            false
        } else {
            try {
                engine.selectDisplay(display.index).getOrThrow()
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        }
        currentCoroutineContext().ensureActive()
        val failureMessage = if (accepted) null else getString(Res.string.session_display_switch_failed)
        if (engine !== engineProvider() ||
            hostId != state.hostId ||
            (engine != null && (!engine.isConnected || engine.sessionGeneration != generation))
        ) {
            return
        }
        if (!accepted) {
            postSideEffect(SessionSideEffect.ShowToast(requireNotNull(failureMessage)))
            return
        }
        reduce {
            state.copy(selectedDisplayIndex = display.index, displayPickerVisible = if (closePicker) false else state.displayPickerVisible)
        }
        postSideEffect(SessionSideEffect.ShowToast("Showing ${display.name}"))
    }
}
