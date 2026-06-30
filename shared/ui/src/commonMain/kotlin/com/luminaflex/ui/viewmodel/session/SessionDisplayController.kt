package com.luminaflex.ui.viewmodel.session

import com.luminaflex.domain.model.RemoteDisplay
import com.luminaflex.engine.protocol.ProtocolEngine
import com.luminaflex.ui.viewmodel.SessionSideEffect
import com.luminaflex.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import org.orbitmvi.orbit.ContainerHost

/**
 * Remote display selection (picker sheet + select/cycle), extracted from
 * [com.luminaflex.ui.viewmodel.SessionViewModel]. The VM remains the single
 * Orbit source of truth for [SessionUiState]; this controller mutates it
 * through the shared [ContainerHost] and exposes its slice as [state].
 */
class SessionDisplayController(
    private val host: ContainerHost<SessionUiState, SessionSideEffect>,
    scope: CoroutineScope,
    private val engineProvider: () -> ProtocolEngine?,
) {
    /** The display-picker slice of [SessionUiState]. */
    data class Slice(
        val displayPickerVisible: Boolean,
        val selectedDisplayIndex: Int,
        val displays: List<RemoteDisplay>,
    )

    private val uiState: StateFlow<SessionUiState> = host.container.stateFlow

    val state: StateFlow<Slice> = uiState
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
        engineProvider()?.selectDisplay(display.index)
        reduce { state.copy(selectedDisplayIndex = display.index, displayPickerVisible = false) }
        postSideEffect(SessionSideEffect.ShowToast("Showing ${display.name}"))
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
        engineProvider()?.selectDisplay(next.index)
        reduce { state.copy(selectedDisplayIndex = next.index) }
        postSideEffect(SessionSideEffect.ShowToast("Showing ${next.name}"))
    }
}
