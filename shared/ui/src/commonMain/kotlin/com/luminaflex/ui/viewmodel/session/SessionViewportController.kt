package com.luminaflex.ui.viewmodel.session

import com.luminaflex.domain.model.RemotePointerMode
import com.luminaflex.domain.model.ViewportPreset
import com.luminaflex.domain.repository.ConfigRepository
import com.luminaflex.engine.protocol.VideoFrame
import com.luminaflex.eventlog.InteractionLogger
import com.luminaflex.ui.viewmodel.SessionSideEffect
import com.luminaflex.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import org.orbitmvi.orbit.ContainerHost

/**
 * Viewport transform, preset bar, and pointer-mode logic, extracted from
 * [com.luminaflex.ui.viewmodel.SessionViewModel] so the VM only orchestrates
 * connection lifecycle. The VM remains the single Orbit source of truth for
 * [SessionUiState]; this controller mutates that state through the shared
 * [ContainerHost] reference and exposes its slice as [state].
 */
class SessionViewportController(
    private val host: ContainerHost<SessionUiState, SessionSideEffect>,
    scope: CoroutineScope,
    private val configRepository: ConfigRepository,
    private val interactionLogger: InteractionLogger,
    private val frameProvider: () -> VideoFrame?,
) {
    /** The viewport / pointer-mode slice of [SessionUiState]. */
    data class Slice(
        val viewportPreset: ViewportPreset,
        val viewportPresetBarVisible: Boolean,
        val availableViewportPresets: List<ViewportPreset>,
        val viewportZoom: Float,
        val viewportPanX: Float,
        val viewportPanY: Float,
        val pointerMode: RemotePointerMode,
    )

    private val uiState: StateFlow<SessionUiState> = host.container.stateFlow

    val state: StateFlow<Slice> =
        uiState
            .map { it.toSlice() }
            .stateIn(scope, SharingStarted.Eagerly, uiState.value.toSlice())

    private fun SessionUiState.toSlice() = Slice(
        viewportPreset = viewportPreset,
        viewportPresetBarVisible = viewportPresetBarVisible,
        availableViewportPresets = availableViewportPresets,
        viewportZoom = viewportZoom,
        viewportPanX = viewportPanX,
        viewportPanY = viewportPanY,
        pointerMode = pointerMode,
    )

    fun toggleViewportPresetBar() = host.intent {
        reduce { state.copy(viewportPresetBarVisible = !state.viewportPresetBarVisible) }
    }

    fun selectViewportPreset(presetId: String) = host.intent {
        val preset =
            state.availableViewportPresets.find { it.id == presetId }
                ?: ViewportPreset.byId(presetId)
        reduce { state.copy(viewportPreset = preset) }
        persistViewportPreset(preset.id)
        postSideEffect(SessionSideEffect.ShowToast("${preset.label} viewport"))
    }

    fun cycleViewportPreset() = host.intent {
        val streamFrame = frameProvider()?.let { it.width to it.height }
        val next = ViewportPreset.cycle(state.viewportPreset, streamFrame)
        val resolved = state.availableViewportPresets.find { it.id == next.id } ?: next
        reduce { state.copy(viewportPreset = resolved, viewportPresetBarVisible = true) }
        persistViewportPreset(resolved.id)
        postSideEffect(SessionSideEffect.ShowToast("${resolved.label} viewport"))
    }

    fun updateViewportTransform(zoom: Float, panX: Float, panY: Float) = host.intent {
        reduce {
            state.copy(
                viewportZoom = zoom.coerceIn(1f, 4f),
                viewportPanX = panX,
                viewportPanY = panY,
            )
        }
    }

    fun resetViewportTransform() = host.intent {
        reduce {
            state.copy(
                viewportZoom = 1f,
                viewportPanX = 0f,
                viewportPanY = 0f,
            )
        }
    }

    fun togglePointerMode() = host.intent {
        val next =
            when (state.pointerMode) {
                RemotePointerMode.TRACKPAD -> RemotePointerMode.ABSOLUTE
                RemotePointerMode.ABSOLUTE -> RemotePointerMode.TRACKPAD
            }
        reduce {
            state.copy(
                pointerMode = next,
                trackpadCursorX = 0.5f,
                trackpadCursorY = 0.5f,
            )
        }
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
