package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.RemotePointerMode
import com.lumina.domain.model.ViewportPreset
import com.lumina.domain.repository.ConfigRepository
import com.lumina.engine.protocol.VideoFrame
import com.lumina.eventlog.InteractionLogger
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import org.orbitmvi.orbit.OrbitContainerHost

/**
 * Viewport transform, preset bar, and pointer-mode logic, extracted from
 * [com.lumina.ui.viewmodel.SessionViewModel] so the VM only orchestrates
 * connection lifecycle. The VM remains the single Orbit source of truth for
 * [SessionUiState]; this controller mutates that state through the shared
 * [OrbitContainerHost] reference; the view model exposes the slice as its own flow.
 */
class SessionViewportController(
    private val host: OrbitContainerHost<SessionUiState, SessionUiState, SessionSideEffect>,
    private val configRepository: ConfigRepository,
    private val interactionLogger: InteractionLogger,
    private val frameProvider: () -> VideoFrame?,
    private val resetPointer: () -> Unit = {},
) {

    fun toggleViewportPresetBar() = host.intent {
        reduce {
            state.copy(
                display = state.display.copy(
                    viewportPresetBarVisible = !state.display.viewportPresetBarVisible,
                ),
            )
        }
    }

    fun selectViewportPreset(presetId: String) = host.intent {
        val preset =
            state.display.availableViewportPresets.find { it.id == presetId }
                ?: ViewportPreset.byId(presetId)
        reduce {
            state.copy(
                display = state.display.copy(
                    viewportPreset = preset,
                ),
            )
        }
        persistViewportPreset(preset.id)
        postSideEffect(SessionSideEffect.ShowToast("${preset.label} viewport"))
    }

    fun cycleViewportPreset() = host.intent {
        val streamFrame = frameProvider()?.let { it.width to it.height }
        val next = ViewportPreset.cycle(state.display.viewportPreset, streamFrame)
        val resolved = state.display.availableViewportPresets.find { it.id == next.id } ?: next
        reduce {
            state.copy(
                display = state.display.copy(
                    viewportPreset = resolved,
                    viewportPresetBarVisible = true,
                ),
            )
        }
        persistViewportPreset(resolved.id)
        postSideEffect(SessionSideEffect.ShowToast("${resolved.label} viewport"))
    }

    fun updateViewportTransform(zoom: Float, panX: Float, panY: Float) = host.intent {
        reduce {
            state.copy(
                display = state.display.copy(
                    viewportZoom = zoom.coerceIn(1f, 4f),
                    viewportPanX = panX,
                    viewportPanY = panY,
                ),
            )
        }
    }

    fun resetViewportTransform() = host.intent {
        reduce {
            state.copy(
                display = state.display.copy(
                    viewportZoom = 1f,
                    viewportPanX = 0f,
                    viewportPanY = 0f,
                ),
            )
        }
    }

    fun togglePointerMode() = host.intent {
        val next =
            when (state.input.pointerMode) {
                RemotePointerMode.TRACKPAD -> RemotePointerMode.ABSOLUTE
                RemotePointerMode.ABSOLUTE -> RemotePointerMode.TRACKPAD
            }
        reduce {
            state.copy(
                input = state.input.copy(
                    pointerMode = next,
                ),
            )
        }
        resetPointer()
        persistPointerMode(next)
        interactionLogger.action("screen.session", "pointer_mode.change", mapOf("mode" to next.id))
        postSideEffect(SessionSideEffect.ShowToast("${next.label} mode"))
    }

    private suspend fun persistViewportPreset(presetId: String) {
        configRepository.updateConfig { config ->
            config.copy(
                viewer = config.viewer.copy(lastViewportPresetId = presetId),
            )
        }
    }

    private suspend fun persistPointerMode(mode: RemotePointerMode) {
        configRepository.updateConfig { config ->
            config.copy(
                viewer = config.viewer.copy(lastPointerMode = mode.id),
            )
        }
    }
}
