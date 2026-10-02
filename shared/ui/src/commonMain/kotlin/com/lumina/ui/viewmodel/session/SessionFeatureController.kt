package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.TransportType
import com.lumina.domain.security.PermissionDecision
import com.lumina.domain.security.SessionPermissionPolicy
import com.lumina.domain.security.SessionPermissions
import com.lumina.engine.protocol.PowerAction
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.rust.RustEngineBridge
import com.lumina.eventlog.InteractionLogger
import com.lumina.ui.platform.saveScreenshotPng
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import org.orbitmvi.orbit.OrbitContainerHost
import kotlin.random.Random

/**
 * Feature toggles + side-effecting actions (curtain, collaboration, audio,
 * recording, switch-sides, reverse scroll, watch-only, annotation, screenshot,
 * whiteboard), extracted from [com.lumina.ui.viewmodel.SessionViewModel].
 * The VM remains the single Orbit source of truth for [SessionUiState]; this
 * controller mutates it through the shared [OrbitContainerHost] and exposes its slice
 * as [state].
 */
class SessionFeatureController(
    private val host: OrbitContainerHost<SessionUiState, SessionUiState, SessionSideEffect>,
    scope: CoroutineScope,
    private val sessionMedia: SessionMediaServices,
    private val interactionLogger: InteractionLogger,
    private val rustBridge: RustEngineBridge,
    private val engineProvider: () -> ProtocolEngine?,
    private val sendWhiteboardToHost: (String) -> Unit = rustBridge::sendWhiteboard,
    private val requestSwitchSidesOnHost: () -> Unit = rustBridge::requestSwitchSides,
    private val setReverseScrollOnHost: suspend (Boolean) -> Unit = { enabled ->
        val activeEngine = engineProvider()
        if (activeEngine?.transport == TransportType.QUIC) {
            activeEngine.setReverseScroll(enabled).getOrThrow()
        } else {
            rustBridge.setReverseScroll(enabled)
        }
    },
) {
    /** Permissions captured just before entering watch-only so leaving restores them. */
    private var permissionsBeforeWatchOnly: SessionPermissions? = null

    /** The feature-toggle slice of [SessionUiState]. */
    data class Slice(
        val curtainMode: Boolean,
        val collaborationEnabled: Boolean,
        val audioEnabled: Boolean,
        val recordingEnabled: Boolean,
        val reverseScroll: Boolean,
        val watchOnlyMode: Boolean,
        val annotationMode: Boolean,
        val screenshotBusy: Boolean,
    )

    private val uiState: StateFlow<SessionUiState> = host.container.stateFlow

    val state: StateFlow<Slice> =
        uiState
            .map { it.toSlice() }
            .stateIn(scope, SharingStarted.Eagerly, uiState.value.toSlice())

    private fun SessionUiState.toSlice() = Slice(
        curtainMode = curtainMode,
        collaborationEnabled = collaborationEnabled,
        audioEnabled = audioEnabled,
        recordingEnabled = recordingEnabled,
        reverseScroll = reverseScroll,
        watchOnlyMode = watchOnlyMode,
        annotationMode = annotationMode,
        screenshotBusy = screenshotBusy,
    )

    fun toggleCurtainMode() = host.intent {
        val enabled = !state.curtainMode
        interactionLogger.action("screen.session", "curtain.toggle", mapOf("enabled" to enabled.toString()))
        sessionMedia
            .sendCurtain(engineProvider(), enabled)
            ?.onSuccess {
                reduce { state.copy(curtainMode = enabled) }
                val message =
                    if (enabled) {
                        "Privacy screen on — locals can't see your desktop"
                    } else {
                        "Privacy screen off"
                    }
                postSideEffect(SessionSideEffect.ShowToast(message))
            }?.onFailure { error ->
                postSideEffect(
                    SessionSideEffect.ShowToast(error.message ?: "Couldn't toggle privacy screen"),
                )
            }
            ?: run {
                reduce { state.copy(curtainMode = enabled) }
            }
    }

    fun toggleCollaboration() = host.intent {
        if (!state.collaborationSupported) {
            postSideEffect(SessionSideEffect.ShowToast("Together mode isn't available for this session"))
            return@intent
        }
        val enabled = !state.collaborationEnabled
        interactionLogger.action("screen.session", "collaboration.toggle", mapOf("enabled" to enabled.toString()))
        if (enabled) {
            sessionMedia.sendCollabCursor(engineProvider(), state.trackpadCursorX, state.trackpadCursorY, active = true)
        } else {
            sessionMedia.sendCollabCursor(engineProvider(), 0f, 0f, active = false)
            reduce { state.copy(collaboratorCursors = emptyMap()) }
        }
        reduce { state.copy(collaborationEnabled = enabled) }
        val message = if (enabled) "Together mode on" else "Together mode off"
        postSideEffect(SessionSideEffect.ShowToast(message))
    }

    fun toggleAudio() = host.intent {
        if (!state.audioSupported || state.connectionStatus != ConnectionStatus.CONNECTED) return@intent
        val activeEngine = engineProvider() ?: return@intent
        val enabled = !state.audioEnabled
        interactionLogger.action("screen.session", "audio.toggle", mapOf("enabled" to enabled.toString()))
        try {
            sessionMedia.setAudioEnabled(enabled, activeEngine)
            if (engineProvider() === activeEngine) reduce { state.copy(audioEnabled = enabled) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (engineProvider() === activeEngine) {
                reduce { state.copy(audioEnabled = sessionMedia.audioPlaybackEnabled) }
                postSideEffect(SessionSideEffect.ShowToast(error.message ?: "Computer audio is unavailable. Try again."))
            }
        }
    }

    fun toggleRecording() = host.intent {
        if (!state.recordingSupported) return@intent
        val enabled = !state.recordingEnabled
        if (enabled) {
            sessionMedia.startRecording(state.hostId)
            postSideEffect(
                SessionSideEffect.ShowToast(
                    sessionMedia.recordingToastMessage(state.partialRecording, starting = true),
                ),
            )
        } else {
            val stop = sessionMedia.stopRecording()
            postSideEffect(
                SessionSideEffect.ShowToast(
                    sessionMedia.recordingToastMessage(state.partialRecording, starting = false, stop = stop),
                ),
            )
        }
        reduce { state.copy(recordingEnabled = enabled) }
    }

    /** Toggle the transparent annotation overlay over the stream. */
    fun toggleAnnotationMode() = host.intent {
        reduce { state.copy(annotationMode = !state.annotationMode) }
    }

    /**
     * Send whiteboard/annotation strokes to the host for relay to other viewers.
     * [pathsJson] is a JSON array of WhiteboardPath objects. Annotations are
     * viewer-local overlays, so this is allowed regardless of input permissions.
     */
    fun sendWhiteboard(pathsJson: String) = host.intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED) return@intent
        try {
            sendWhiteboardToHost(pathsJson)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            postSideEffect(SessionSideEffect.ShowToast("Drawing could not be shared. Try again."))
        }
    }

    fun takeScreenshot(copyToClipboard: Boolean = false) = host.intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED || state.screenshotBusy) return@intent
        reduce { state.copy(screenshotBusy = true) }
        val saved =
            runCatching {
                val frame = rustBridge.captureScreenshot()
                if (copyToClipboard) {
                    if (com.lumina.ui.platform.copyScreenshotPng(frame.width, frame.height, frame.data, frame.stride)) "copied" else null
                } else {
                    saveScreenshotPng(
                        width = frame.width,
                        height = frame.height,
                        rgba = frame.data,
                        stride = frame.stride,
                    )
                }
            }.getOrNull()
        reduce { state.copy(screenshotBusy = false) }
        postSideEffect(
            SessionSideEffect.ShowToast(
                if (saved ==
                    "copied"
                ) {
                    "Screenshot copied"
                } else {
                    saved?.let { "Saved screenshot to $it" } ?: "Couldn't capture screenshot"
                },
            ),
        )
    }

    fun switchSides() = host.intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED) return@intent
        try {
            requestSwitchSidesOnHost()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            postSideEffect(SessionSideEffect.ShowToast("Couldn’t switch sides. Try again."))
        }
    }

    /**
     * Request that the live session be handed off to another device. Generates a
     * unique transfer id, asks the host to relay it via [RustEngineBridge.sendSessionTransfer],
     * and surfaces the outcome as a toast.
     */
    fun transferSession(targetDeviceId: String, message: String?) = host.intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED) return@intent
        val transferId = "xfer-" + Random.nextLong(0, Long.MAX_VALUE).toString(16)
        interactionLogger.action("screen.session", "session.transfer", mapOf("target" to targetDeviceId))
        runCatching {
            rustBridge.sendSessionTransfer(transferId, state.hostId, targetDeviceId, message)
        }.onSuccess {
            postSideEffect(SessionSideEffect.ShowToast("Session transfer requested"))
        }.onFailure { error ->
            postSideEffect(SessionSideEffect.ShowToast(error.message ?: "Transfer failed"))
        }
    }

    /**
     * Start or stop the host-side VPN tunnel. Tunnels require admin/root on the
     * remote host; failures (e.g. insufficient privileges) surface as a toast.
     */
    fun toggleVpn() = host.intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED) return@intent
        val activating = !state.vpnTunnelActive
        interactionLogger.action("screen.session", "vpn.toggle", mapOf("active" to activating.toString()))
        runCatching {
            if (activating) {
                val config = """{"tunnelName":"luminavpn0","mtu":1400,"subnet":"10.8.0.0/24"}"""
                rustBridge.startVpnTunnel(config)
            } else {
                rustBridge.stopVpnTunnel()
            }
        }.onSuccess {
            reduce { state.copy(vpnTunnelActive = activating) }
            postSideEffect(
                SessionSideEffect.ShowToast(if (activating) "VPN tunnel started" else "VPN tunnel stopped"),
            )
        }.onFailure { error ->
            postSideEffect(SessionSideEffect.ShowToast(error.message ?: "VPN failed — needs admin/root privileges"))
        }
    }

    fun toggleReverseScroll() = host.intent {
        val enabled = !state.reverseScroll
        if (state.connectionStatus == ConnectionStatus.CONNECTED) {
            try {
                setReverseScrollOnHost(enabled)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                postSideEffect(SessionSideEffect.ShowToast("Couldn’t change scroll direction. Try again."))
                return@intent
            }
        }
        reduce { state.copy(reverseScroll = enabled) }
    }

    fun toggleWatchOnlyMode() = host.intent {
        val watchOnly = !state.watchOnlyMode
        interactionLogger.action("screen.session", "watch_only.toggle", mapOf("enabled" to watchOnly.toString()))
        reduce {
            if (watchOnly) {
                permissionsBeforeWatchOnly = state.permissions
                state.copy(
                    watchOnlyMode = true,
                    permissions = SessionPermissions.WatchOnly,
                    keyboardSheetVisible = false,
                    touchBarSheetVisible = false,
                )
            } else {
                val restored = permissionsBeforeWatchOnly ?: SessionPermissions.FullControl
                permissionsBeforeWatchOnly = null
                state.copy(
                    watchOnlyMode = false,
                    permissions = restored,
                )
            }
        }
        if (watchOnly) {
            postSideEffect(SessionSideEffect.ShowToast("Watch only — your touches won't move the remote mouse"))
        }
    }

    /**
     * Dispatch a remote power action (reboot / shutdown / lock / logoff) to the
     * host. Gated by the viewer-side [SessionPermissions.allowPowerActions]
     * profile; the host additionally gates execution behind its `--allow-power-actions` flag.
     */
    fun performPowerAction(action: PowerAction) = host.intent {
        val decision = SessionPermissionPolicy.checkPowerAction(state.permissions)
        if (decision is PermissionDecision.Deny) {
            postSideEffect(SessionSideEffect.ShowToast(decision.reason))
            return@intent
        }
        interactionLogger.action("screen.session", "power.action", mapOf("action" to action.wireName))
        sessionMedia
            .sendPowerAction(engineProvider(), action)
            ?.onSuccess {
                val message =
                    when (action) {
                        PowerAction.REBOOT -> "Rebooting remote host…"
                        PowerAction.SHUTDOWN -> "Shutting down remote host…"
                        PowerAction.LOCK -> "Locking remote screen…"
                        PowerAction.LOGOFF -> "Logging off remote session…"
                    }
                postSideEffect(SessionSideEffect.ShowToast(message))
            }?.onFailure { error ->
                postSideEffect(
                    SessionSideEffect.ShowToast(error.message ?: "Power action failed"),
                )
            }
    }
}
