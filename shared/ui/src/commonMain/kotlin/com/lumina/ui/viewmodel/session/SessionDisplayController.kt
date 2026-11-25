package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.RemoteDisplay
import com.lumina.engine.protocol.DisplaySelectionOutcome
import com.lumina.engine.protocol.LuminaProtocolEngine
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.WebRtcProtocolEngine
import com.lumina.ui.platform.canConfirmMonitorPresentation
import com.lumina.ui.res.Res
import com.lumina.ui.res.session_display_switch_failed
import com.lumina.ui.res.session_display_switch_presentation_unavailable
import com.lumina.ui.res.session_display_switch_requested
import com.lumina.ui.text.uiText
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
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
    private val selection = Mutex()

    /** Catalog slots may reorder or be reused; only the same named output keeps the selection. */
    fun onDisplays(displays: List<RemoteDisplay>, isCurrent: () -> Boolean = { true }) = host.intent {
        if (!isCurrent()) return@intent
        reduce {
            if (!isCurrent()) return@reduce state
            val selectedName = state.display.selectedDisplayName
                ?: state.display.displays.singleOrNull { it.index == state.display.selectedDisplayIndex }?.name?.takeIf { it.isNotBlank() }
            val selected = if (selectedName != null) {
                // Connector names are unique on Omarchy. An ambiguous friendly
                // label on another host must not silently choose a different monitor.
                displays.filter { it.name == selectedName }.singleOrNull()
            } else {
                displays.singleOrNull { it.index == state.display.selectedDisplayIndex }
                    ?: displays.firstOrNull().takeIf { state.display.displays.isEmpty() }
            }
            state.copy(
                display = state.display.copy(
                    displays = displays,
                    selectedDisplayIndex = selected?.index ?: -1,
                    selectedDisplayName = selectedName ?: selected?.name?.takeIf { it.isNotBlank() },
                ),
            )
        }
    }

    fun showDisplayPicker() = host.intent {
        if (state.display.displays.isEmpty()) return@intent
        if (state.display.displays.size == 1 && state.display.displays.any { it.index == state.display.selectedDisplayIndex }) return@intent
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
        if (displays.size > 2 || displays.none { it.index == state.display.selectedDisplayIndex }) {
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
        if (!selection.tryLock()) return
        try {
            completeDisplaySwitch(display, closePicker)
        } finally {
            selection.unlock()
        }
    }

    private suspend fun Syntax<SessionUiState, SessionSideEffect>.completeDisplaySwitch(display: RemoteDisplay, closePicker: Boolean) {
        val engine = engineProvider()
        val awaitsPresentation = engine is LuminaProtocolEngine || engine is WebRtcProtocolEngine
        if (awaitsPresentation && !canConfirmMonitorPresentation) {
            postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.session_display_switch_presentation_unavailable)))
            return
        }
        val hostId = state.connection.hostId
        val generation = engine?.sessionGeneration
        val outcome = try {
            engine?.selectDisplay(display)?.getOrThrow()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        currentCoroutineContext().ensureActive()
        fun ownsSelection() = engine === engineProvider() &&
            hostId == state.connection.hostId &&
            (engine == null || (engine.isConnected && engine.sessionGeneration == generation))
        if (!ownsSelection()) return
        if (outcome == null) {
            postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.session_display_switch_failed)))
            return
        }
        reduce {
            if (!ownsSelection()) return@reduce state
            val shown = if (outcome == DisplaySelectionOutcome.Changed) {
                state.display.displays.singleOrNull { it.index == display.index && it.name == display.name }
                    ?: state.display.displays.singleOrNull { it.name == display.name }
            } else {
                null
            }
            state.copy(
                display = state.display.copy(
                    selectedDisplayIndex = shown?.index ?: -1,
                    selectedDisplayName = shown?.name?.takeIf { it.isNotBlank() },
                    displayPickerVisible = if (closePicker) false else state.display.displayPickerVisible,
                ),
            )
        }
        if (outcome == DisplaySelectionOutcome.PicturePending && ownsSelection()) {
            postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.session_display_switch_requested, display.name)))
        }
    }
}
