package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.RemotePointerMode
import com.lumina.domain.model.ViewportPreset
import com.lumina.domain.repository.ConfigRepository
import com.lumina.engine.protocol.VideoFrame
import com.lumina.eventlog.InteractionLogger
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_mode
import com.lumina.ui.res.msg_viewport
import com.lumina.ui.text.uiText
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.orbitmvi.orbit.OrbitContainerHost

/**
 * The pinch camera over the remote picture: the layer scales by [zoom] about its
 * centre, then moves by ([panX], [panY]) pixels. 1x with no pan fits the picture.
 */
data class SessionViewportTransform(
    val zoom: Float = 1f,
    val panX: Float = 0f,
    val panY: Float = 0f,
    val heldPointer: SessionPointerController.Position? = null,
)

/** A camera that never moves, for pictures without a pinch owner (previews, fixtures). */
internal val FittedViewportTransform: StateFlow<SessionViewportTransform> =
    MutableStateFlow(SessionViewportTransform()).asStateFlow()

/**
 * Viewport transform, preset bar, and pointer-mode logic, extracted from
 * [com.lumina.ui.viewmodel.SessionViewModel] so the VM only orchestrates
 * connection lifecycle. The VM remains the single Orbit source of truth for
 * [SessionUiState]; this controller mutates that state through the shared
 * [OrbitContainerHost] reference; the view model exposes the slice as its own flow.
 *
 * The pinch transform is the exception: it changes on every pointer event of a
 * pinch, so it lives in its own [transform] side-channel (like the video frames)
 * instead of [SessionUiState]. It is also the single owner of zoom and pan: the
 * gesture modifier reads and writes it, so "Fit" and the next pinch agree.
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
        postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_viewport, preset.label)))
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
        postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_viewport, resolved.label)))
    }

    private val transformSink = MutableStateFlow(SessionViewportTransform())

    /** Current pinch transform, updated synchronously so a gesture reads back what it wrote. */
    val transform: StateFlow<SessionViewportTransform> = transformSink.asStateFlow()

    fun updateViewportTransform(zoom: Float, panX: Float, panY: Float, heldPointer: SessionPointerController.Position? = null) {
        transformSink.value = SessionViewportTransform(zoom.coerceIn(1f, 4f), panX, panY, heldPointer)
    }

    fun resetViewportTransform() {
        transformSink.value = SessionViewportTransform()
    }

    fun togglePointerMode() {
        val next = when (host.container.stateFlow.value.input.pointerMode) {
            RemotePointerMode.TRACKPAD -> RemotePointerMode.ABSOLUTE
            RemotePointerMode.ABSOLUTE -> RemotePointerMode.TRACKPAD
        }
        setPointerMode(next)
    }

    fun setPointerMode(mode: RemotePointerMode) = host.intent {
        if (state.input.pointerMode == mode) return@intent
        reduce {
            state.copy(
                input = state.input.copy(
                    pointerMode = mode,
                ),
            )
        }
        resetPointer()
        persistPointerMode(mode)
        interactionLogger.action("screen.session", "pointer_mode.change", mapOf("mode" to mode.id))
        postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_mode, mode.label)))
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
