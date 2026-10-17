package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.security.PermissionDecision
import com.lumina.domain.security.SessionPermissionPolicy
import com.lumina.domain.security.SessionPermissions
import com.lumina.engine.protocol.PowerAction
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.eventlog.InteractionLogger
import com.lumina.ui.platform.saveScreenshotPng
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import org.orbitmvi.orbit.OrbitContainerHost
import kotlin.random.Random

/**
 * Feature toggles + side-effecting actions (collaboration, audio,
 * recording, switch-sides, reverse scroll, watch-only, annotation, screenshot,
 * whiteboard), extracted from [com.lumina.ui.viewmodel.SessionViewModel].
 * The VM remains the single Orbit source of truth for [SessionUiState]; this
 * controller mutates it through the shared [OrbitContainerHost]; the view model exposes the
 * slice as its own flow.
 */
class SessionFeatureController(
    private val host: OrbitContainerHost<SessionUiState, SessionUiState, SessionSideEffect>,
    private val sessionMedia: SessionMediaServices,
    private val interactionLogger: InteractionLogger,
    private val engineProvider: () -> ProtocolEngine?,
    private val pointerPosition: () -> SessionPointerController.Position = { SessionPointerController.Position() },

) {
    /** Permissions captured just before entering watch-only so leaving restores them. */
    private var permissionsBeforeWatchOnly: SessionPermissions? = null

    private val uiState: StateFlow<SessionUiState> = host.container.stateFlow

    fun toggleCollaboration() = host.intent {
        if (state.connection.browserScreenViewOnly) return@intent
        if (!state.media.collaborationSupported) {
            postSideEffect(SessionSideEffect.ShowToast("Together mode isn’t available for this session"))
            return@intent
        }
        val enabled = !state.media.collaborationEnabled
        interactionLogger.action("screen.session", "collaboration.toggle", mapOf("enabled" to enabled.toString()))
        if (enabled) {
            sessionMedia.sendCollabCursor(engineProvider(), pointerPosition().x, pointerPosition().y, active = true)
        } else {
            sessionMedia.sendCollabCursor(engineProvider(), 0f, 0f, active = false)
            reduce {
                state.copy(
                    media = state.media.copy(
                        collaboratorCursors = emptyMap(),
                    ),
                )
            }
        }
        reduce {
            state.copy(
                media = state.media.copy(
                    collaborationEnabled = enabled,
                ),
            )
        }
        val message = if (enabled) "Together mode on" else "Together mode off"
        postSideEffect(SessionSideEffect.ShowToast(message))
    }

    fun toggleAudio() = host.intent {
        if (state.connection.browserScreenViewOnly) return@intent
        if (!state.media.audioSupported || state.connection.connectionStatus != ConnectionStatus.CONNECTED) return@intent
        val activeEngine = engineProvider() ?: return@intent
        val enabled = !state.media.audioEnabled
        val owner = SessionEngineOwner(activeEngine, state.connection.hostId)
        interactionLogger.action("screen.session", "audio.toggle", mapOf("enabled" to enabled.toString()))
        try {
            val accepted = sessionMedia.setAudioEnabled(enabled, activeEngine) {
                owner.isCurrent(engineProvider(), uiState.value.connection.hostId)
            }
            if (accepted && owner.isCurrent(engineProvider(), state.connection.hostId)) {
                reduce {
                    state.copy(
                        media = state.media.copy(
                            audioEnabled = enabled,
                        ),
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (owner.isCurrent(engineProvider(), state.connection.hostId)) {
                reduce {
                    state.copy(
                        media = state.media.copy(
                            audioEnabled = sessionMedia.audioPlaybackEnabled,
                        ),
                    )
                }
                postSideEffect(SessionSideEffect.ShowToast(error.message ?: "Computer audio is unavailable. Try again."))
            }
        }
    }

    /** A recording stopped on its own (size limit, storage failure): export what was captured and say so. */
    fun finishInterruptedRecording(interruption: SessionMediaServices.RecordingInterruption) = host.intent {
        val capture = try {
            sessionMedia.captureRecordingStop(interruption)
        } catch (_: Exception) {
            null
        } ?: return@intent
        val originalHost = state.connection.hostId
        val originalEngine = engineProvider()
        reduce {
            state.copy(
                media = state.media.copy(
                    recordingEnabled = false,
                ),
            )
        }
        val stopped = try {
            sessionMedia.exportRecording(capture)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        if (originalHost != state.connection.hostId || originalEngine !== engineProvider()) return@intent
        val path = stopped?.exportedPath ?: stopped?.path
        postSideEffect(
            SessionSideEffect.ShowToast(
                if (path != null) "${interruption.reason} Saved to $path" else "Recording couldn’t be saved. Check available storage.",
            ),
        )
    }

    fun toggleRecording() = host.intent {
        if (state.connection.browserScreenViewOnly) return@intent
        if (!state.media.recordingSupported) return@intent
        val enabled = !state.media.recordingEnabled
        try {
            if (enabled) {
                sessionMedia.startRecording(state.connection.hostId)
                reduce {
                    state.copy(
                        media = state.media.copy(
                            recordingEnabled = sessionMedia.sessionRecordingActive,
                        ),
                    )
                }
                postSideEffect(
                    SessionSideEffect.ShowToast(sessionMedia.recordingToastMessage(state.media.partialRecording, starting = true)),
                )
            } else {
                // Stop admitting frames before the potentially slow export starts.
                reduce {
                    state.copy(
                        media = state.media.copy(
                            recordingEnabled = false,
                        ),
                    )
                }
                val stop = sessionMedia.stopRecording()
                postSideEffect(
                    SessionSideEffect.ShowToast(
                        sessionMedia.recordingToastMessage(state.media.partialRecording, starting = false, stop = stop),
                    ),
                )
            }
        } catch (cancelled: CancellationException) {
            reduce {
                state.copy(
                    media = state.media.copy(
                        recordingEnabled = sessionMedia.sessionRecordingActive,
                    ),
                )
            }
            throw cancelled
        } catch (_: Exception) {
            reduce {
                state.copy(
                    media = state.media.copy(
                        recordingEnabled = sessionMedia.sessionRecordingActive,
                    ),
                )
            }
            postSideEffect(
                SessionSideEffect.ShowToast(if (enabled) "Couldn’t start recording. Try again." else "Couldn’t save recording. Try again."),
            )
        }
    }

    /** Toggle the transparent annotation overlay over the stream. */
    fun toggleAnnotationMode() = host.intent {
        reduce {
            state.copy(
                input = state.input.copy(
                    annotationMode = !state.input.annotationMode,
                ),
            )
        }
    }

    /**
     * Send whiteboard/annotation strokes to the host for relay to other viewers.
     * [pathsJson] is a JSON array of WhiteboardPath objects. Annotations are
     * viewer-local overlays, so this is allowed regardless of input permissions.
     */
    fun sendWhiteboard(pathsJson: String) = host.intent {
        if (state.connection.browserScreenViewOnly) return@intent
        if (state.connection.connectionStatus != ConnectionStatus.CONNECTED) return@intent
        val engine = engineProvider()?.takeIf { it.isConnected } ?: return@intent
        val owner = SessionEngineOwner(engine, state.connection.hostId)
        try {
            engine.sendWhiteboard(pathsJson).getOrThrow()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (!owner.isCurrent(engineProvider(), state.connection.hostId)) return@intent
            postSideEffect(SessionSideEffect.ShowToast("Drawing could not be shared. Try again."))
        }
    }

    private var screenshotRequest = 0L

    fun takeScreenshot(copyToClipboard: Boolean = false) = host.intent {
        if (state.connection.connectionStatus != ConnectionStatus.CONNECTED || state.media.screenshotBusy) return@intent
        val engine = engineProvider()?.takeIf { it.isConnected } ?: return@intent
        val owner = SessionEngineOwner(engine, state.connection.hostId)
        val request = ++screenshotRequest
        reduce {
            state.copy(
                media = state.media.copy(
                    screenshotBusy = true,
                ),
            )
        }
        var saved: String? = null
        try {
            val frame = engine.captureScreenshot().getOrThrow()
            if (!owner.isCurrent(engineProvider(), state.connection.hostId)) return@intent
            saved = if (copyToClipboard) {
                if (com.lumina.ui.platform.copyScreenshotPng(frame.width, frame.height, frame.data, frame.stride)) "copied" else null
            } else {
                saveScreenshotPng(frame.width, frame.height, frame.data, frame.stride)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The final notification reports a recoverable failure for the same connection only.
        } finally {
            if (request == screenshotRequest) {
                reduce {
                    state.copy(
                        media = state.media.copy(
                            screenshotBusy = false,
                        ),
                    )
                }
            }
        }
        if (!owner.isCurrent(engineProvider(), state.connection.hostId)) return@intent
        postSideEffect(
            SessionSideEffect.ShowToast(
                if (saved == "copied") "Screenshot copied" else saved?.let { "Saved screenshot to $it" } ?: "Couldn’t capture screenshot",
            ),
        )
    }

    fun switchSides() = host.intent {
        if (state.connection.browserScreenViewOnly) return@intent
        if (state.connection.connectionStatus != ConnectionStatus.CONNECTED) return@intent
        val engine = engineProvider()?.takeIf { it.isConnected } ?: return@intent
        val owner = SessionEngineOwner(engine, state.connection.hostId)
        try {
            engine.requestSwitchSides().getOrThrow()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (!owner.isCurrent(engineProvider(), state.connection.hostId)) return@intent
            postSideEffect(SessionSideEffect.ShowToast("Couldn’t switch sides. Try again."))
        }
    }

    /**
     * Request that the live session be handed off to another device. Generates a
     * unique transfer id, asks the host to relay it via [ProtocolEngine.sendSessionTransfer],
     * and surfaces the outcome as a toast.
     */
    fun transferSession(targetDeviceId: String, message: String?) = host.intent {
        if (state.connection.browserScreenViewOnly) return@intent
        if (state.connection.connectionStatus != ConnectionStatus.CONNECTED) return@intent
        val transferId = "xfer-" + Random.nextLong(0, Long.MAX_VALUE).toString(16)
        interactionLogger.action("screen.session", "session.transfer", mapOf("target" to targetDeviceId))
        val engine = engineProvider()?.takeIf { it.isConnected } ?: return@intent
        val owner = SessionEngineOwner(engine, state.connection.hostId)
        val result = engine.sendSessionTransfer(transferId, state.connection.hostId, targetDeviceId, message)
        (result.exceptionOrNull() as? CancellationException)?.let { throw it }
        if (!owner.isCurrent(engineProvider(), state.connection.hostId)) return@intent
        result.onSuccess {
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
        if (state.connection.browserScreenViewOnly) return@intent
        val permission = SessionPermissionPolicy.checkTunnel(state.input.permissions)
        if (permission is PermissionDecision.Deny) {
            postSideEffect(SessionSideEffect.ShowToast(permission.reason))
            return@intent
        }
        if (state.connection.connectionStatus != ConnectionStatus.CONNECTED) return@intent
        val activating = !state.tools.vpnTunnelActive
        interactionLogger.action("screen.session", "vpn.toggle", mapOf("active" to activating.toString()))
        val engine = engineProvider()?.takeIf { it.isConnected } ?: return@intent
        val owner = SessionEngineOwner(engine, state.connection.hostId)
        val result = if (activating) {
            val config = """{"tunnelName":"luminavpn0","mtu":1400,"subnet":"10.8.0.0/24"}"""
            engine.startVpnTunnel(config)
        } else {
            engine.stopVpnTunnel()
        }
        (result.exceptionOrNull() as? CancellationException)?.let { throw it }
        if (!owner.isCurrent(engineProvider(), state.connection.hostId)) return@intent
        result.onSuccess {
            reduce {
                state.copy(
                    tools = state.tools.copy(
                        vpnTunnelActive = activating,
                    ),
                )
            }
            postSideEffect(
                SessionSideEffect.ShowToast(if (activating) "VPN tunnel started" else "VPN tunnel stopped"),
            )
        }.onFailure { error ->
            postSideEffect(SessionSideEffect.ShowToast(error.message ?: "VPN failed — needs admin/root privileges"))
        }
    }

    fun toggleReverseScroll() = host.intent {
        if (state.connection.browserScreenViewOnly) return@intent
        val enabled = !state.input.reverseScroll
        val engine = engineProvider()
        val owner = engine?.let { SessionEngineOwner(it, state.connection.hostId) }
        if (state.connection.connectionStatus == ConnectionStatus.CONNECTED && engine?.scrollDirectionHandledByHost == true) {
            try {
                engine.setReverseScroll(enabled).getOrThrow()
                if (owner?.isCurrent(engineProvider(), state.connection.hostId) != true) return@intent
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (owner?.isCurrent(engineProvider(), state.connection.hostId) != true) return@intent
                postSideEffect(SessionSideEffect.ShowToast("Couldn’t change scroll direction. Try again."))
                return@intent
            }
        }
        reduce {
            state.copy(
                input = state.input.copy(
                    reverseScroll = enabled,
                ),
            )
        }
    }

    fun toggleWatchOnlyMode() = host.intent {
        if (state.connection.browserScreenViewOnly) return@intent
        val watchOnly = !state.input.watchOnlyMode
        interactionLogger.action("screen.session", "watch_only.toggle", mapOf("enabled" to watchOnly.toString()))
        reduce {
            if (watchOnly) {
                permissionsBeforeWatchOnly = state.input.permissions
                state.copy(
                    input = state.input.copy(
                        watchOnlyMode = true,
                        permissions = SessionPermissions.WatchOnly,
                        keyboardSheetVisible = false,
                        touchBarSheetVisible = false,
                    ),
                )
            } else {
                val restored = permissionsBeforeWatchOnly ?: SessionPermissions.FullControl
                permissionsBeforeWatchOnly = null
                state.copy(
                    input = state.input.copy(
                        watchOnlyMode = false,
                        permissions = restored,
                    ),
                )
            }
        }
        if (watchOnly) {
            postSideEffect(SessionSideEffect.ShowToast("Watch only — your touches won’t move the remote mouse"))
        }
    }

    /**
     * Dispatch a remote power action (reboot / shutdown / lock / logoff) to the
     * host. Gated by the viewer-side [SessionPermissions.allowPowerActions]
     * profile; the host additionally gates execution behind its `--allow-power-actions` flag.
     */
    fun performPowerAction(action: PowerAction) = host.intent {
        if (state.connection.browserScreenViewOnly) return@intent
        val decision = SessionPermissionPolicy.checkPowerAction(state.input.permissions)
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
                    SessionSideEffect.ShowToast(error.message ?: "The other computer refused that. Power actions may be turned off there."),
                )
            }
    }
}
