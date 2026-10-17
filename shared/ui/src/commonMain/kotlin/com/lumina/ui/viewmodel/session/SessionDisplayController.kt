package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.RemoteDisplay
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.ui.res.Res
import com.lumina.ui.res.session_display_switch_failed
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.jetbrains.compose.resources.getString
import org.orbitmvi.orbit.OrbitContainerHost
import org.orbitmvi.orbit.syntax.Syntax

/**
 * Remote display selection (picker sheet + select/cycle), extracted from
 * [com.lumina.ui.viewmodel.SessionViewModel]. The VM remains the single
 * Orbit source of truth for [SessionUiState]; this controller mutates it
 * through the shared [OrbitContainerHost]; the view model exposes the slice as its own flow.
 */
class SessionDisplayController(
    private val host: OrbitContainerHost<SessionUiState, SessionUiState, SessionSideEffect>,
    private val engineProvider: () -> ProtocolEngine?,
) {

    /** The engine reported its displays; keep the selection when it still exists. */
    fun onDisplays(displays: List<RemoteDisplay>) = host.intent {
        reduce {
            val keepSelection = displays.any { it.index == state.display.selectedDisplayIndex }
            state.copy(
                display = state.display.copy(
                    displays = displays,
                    selectedDisplayIndex = when {
                        keepSelection -> state.display.selectedDisplayIndex
                        else -> displays.firstOrNull()?.index ?: 0
                    },
                ),
            )
        }
    }

    fun showDisplayPicker() = host.intent {
        if (state.display.displays.size <= 1) return@intent
        reduce {
            state.copy(
                display = state.display.copy(
                    displayPickerVisible = true,
                ),
            )
        }
    }

    fun dismissDisplayPicker() = host.intent {
        reduce {
            state.copy(
                display = state.display.copy(
                    displayPickerVisible = false,
                ),
            )
        }
    }

    fun selectDisplay(index: Int) = host.intent {
        val display = state.display.displays.find { it.index == index } ?: return@intent
        switchDisplay(display, closePicker = true)
    }

    fun cycleDisplay() = host.intent {
        val displays = state.display.displays
        if (displays.isEmpty()) return@intent
        if (displays.size > 2) {
            reduce {
                state.copy(
                    display = state.display.copy(
                        displayPickerVisible = true,
                    ),
                )
            }
            return@intent
        }
        val currentIndex = displays.indexOfFirst { it.index == state.display.selectedDisplayIndex }.coerceAtLeast(0)
        val next = displays[(currentIndex + 1) % displays.size]
        switchDisplay(next, closePicker = false)
    }

    private suspend fun Syntax<SessionUiState, SessionSideEffect>.switchDisplay(display: RemoteDisplay, closePicker: Boolean) {
        val engine = engineProvider()
        val hostId = state.connection.hostId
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
            hostId != state.connection.hostId ||
            (engine != null && (!engine.isConnected || engine.sessionGeneration != generation))
        ) {
            return
        }
        if (!accepted) {
            postSideEffect(SessionSideEffect.ShowToast(requireNotNull(failureMessage)))
            return
        }
        reduce {
            state.copy(
                display = state.display.copy(
                    selectedDisplayIndex = display.index,
                    displayPickerVisible = if (closePicker) false else state.display.displayPickerVisible,
                ),
            )
        }
        postSideEffect(SessionSideEffect.ShowToast("Showing ${display.name}"))
    }
}
