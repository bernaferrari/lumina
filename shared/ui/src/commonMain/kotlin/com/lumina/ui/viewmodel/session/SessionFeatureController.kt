package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.security.PermissionDecision
import com.lumina.domain.security.SessionPermissionPolicy
import com.lumina.domain.security.SessionPermissions
import com.lumina.engine.protocol.PowerAction
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.eventlog.InteractionLogger
import com.lumina.ui.platform.saveScreenshotPng
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_computer_audio_is_unavailable_try_again
import com.lumina.ui.res.msg_couldn_t_capture_screenshot
import com.lumina.ui.res.msg_couldn_t_change_scroll_direction_try
import com.lumina.ui.res.msg_couldn_t_save_recording_try_again
import com.lumina.ui.res.msg_couldn_t_start_recording_try_again
import com.lumina.ui.res.msg_couldn_t_switch_sides_try_again
import com.lumina.ui.res.msg_drawing_could_not_be_shared_try
import com.lumina.ui.res.msg_locking_remote_screen
import com.lumina.ui.res.msg_logging_off_remote_session
import com.lumina.ui.res.msg_rebooting_remote_host
import com.lumina.ui.res.msg_recording_couldn_t_be_saved_check
import com.lumina.ui.res.msg_saved_screenshot_to
import com.lumina.ui.res.msg_saved_to
import com.lumina.ui.res.msg_screenshot_copied
import com.lumina.ui.res.msg_session_transfer_not_supported
import com.lumina.ui.res.msg_session_transfer_requested
import com.lumina.ui.res.msg_shutting_down_remote_host
import com.lumina.ui.res.msg_switch_sides_not_supported
import com.lumina.ui.res.msg_the_other_computer_refused_that_power
import com.lumina.ui.res.msg_together_mode_isn_t_available_for
import com.lumina.ui.res.msg_together_mode_off
import com.lumina.ui.res.msg_together_mode_on
import com.lumina.ui.res.msg_transfer_failed
import com.lumina.ui.res.msg_vpn_failed_needs_admin_root_privileges
import com.lumina.ui.res.msg_vpn_tunnel_started
import com.lumina.ui.res.msg_vpn_tunnel_stopped
import com.lumina.ui.res.msg_watch_only_your_touches_won_t
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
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
            postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_together_mode_isn_t_available_for)))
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
        val message = if (enabled) uiText(Res.string.msg_together_mode_on) else uiText(Res.string.msg_together_mode_off)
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
                postSideEffect(
                    SessionSideEffect.ShowToast(
                        error.message?.let(::verbatim) ?: uiText(Res.string.msg_computer_audio_is_unavailable_try_again),
                    ),
                )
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
                if (path !=
                    null
                ) {
                    uiText(Res.string.msg_saved_to, interruption.reason, path)
                } else {
                    uiText(Res.string.msg_recording_couldn_t_be_saved_check)
                },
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
                SessionSideEffect.ShowToast(
                    if (enabled) {
                        uiText(
                            Res.string.msg_couldn_t_start_recording_try_again,
                        )
                    } else {
                        uiText(Res.string.msg_couldn_t_save_recording_try_again)
                    },
                ),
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
            postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_drawing_could_not_be_shared_try)))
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
                if (saved ==
                    "copied"
                ) {
                    uiText(Res.string.msg_screenshot_copied)
                } else {
                    saved?.let { uiText(Res.string.msg_saved_screenshot_to, it) }
                        ?: uiText(Res.string.msg_couldn_t_capture_screenshot)
                },
            ),
        )
    }

    fun switchSides() = host.intent {
        if (state.connection.browserScreenViewOnly) return@intent
        if (state.connection.connectionStatus != ConnectionStatus.CONNECTED) return@intent
        val engine = engineProvider()?.takeIf { it.isConnected } ?: return@intent
        if (!engine.supportsSwitchSides) {
            postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_switch_sides_not_supported)))
            return@intent
        }
        val owner = SessionEngineOwner(engine, state.connection.hostId)
        try {
            engine.requestSwitchSides().getOrThrow()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (!owner.isCurrent(engineProvider(), state.connection.hostId)) return@intent
            postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_couldn_t_switch_sides_try_again)))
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
        val engine = engineProvider()?.takeIf { it.isConnected } ?: return@intent
        if (!engine.supportsSessionTransfer) {
            postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_session_transfer_not_supported)))
            return@intent
        }
        val transferId = "xfer-" + Random.nextLong(0, Long.MAX_VALUE).toString(16)
        interactionLogger.action("screen.session", "session.transfer", mapOf("target" to targetDeviceId))
        val owner = SessionEngineOwner(engine, state.connection.hostId)
        val result = engine.sendSessionTransfer(transferId, state.connection.hostId, targetDeviceId, message)
        (result.exceptionOrNull() as? CancellationException)?.let { throw it }
        if (!owner.isCurrent(engineProvider(), state.connection.hostId)) return@intent
        result.onSuccess {
            postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_session_transfer_requested)))
        }.onFailure { error ->
            postSideEffect(SessionSideEffect.ShowToast(error.message?.let(::verbatim) ?: uiText(Res.string.msg_transfer_failed)))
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
            postSideEffect(SessionSideEffect.ShowToast(permissionDenialText(permission.reason)))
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
                SessionSideEffect.ShowToast(
                    if (activating) uiText(Res.string.msg_vpn_tunnel_started) else uiText(Res.string.msg_vpn_tunnel_stopped),
                ),
            )
        }.onFailure { error ->
            postSideEffect(
                SessionSideEffect.ShowToast(
                    error.message?.let(::verbatim) ?: uiText(Res.string.msg_vpn_failed_needs_admin_root_privileges),
                ),
            )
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
                postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_couldn_t_change_scroll_direction_try)))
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
            postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_watch_only_your_touches_won_t)))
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
            postSideEffect(SessionSideEffect.ShowToast(permissionDenialText(decision.reason)))
            return@intent
        }
        interactionLogger.action("screen.session", "power.action", mapOf("action" to action.wireName))
        sessionMedia
            .sendPowerAction(engineProvider(), action)
            ?.onSuccess {
                val message =
                    when (action) {
                        PowerAction.REBOOT -> uiText(Res.string.msg_rebooting_remote_host)
                        PowerAction.SHUTDOWN -> uiText(Res.string.msg_shutting_down_remote_host)
                        PowerAction.LOCK -> uiText(Res.string.msg_locking_remote_screen)
                        PowerAction.LOGOFF -> uiText(Res.string.msg_logging_off_remote_session)
                    }
                postSideEffect(SessionSideEffect.ShowToast(message))
            }?.onFailure { error ->
                postSideEffect(
                    SessionSideEffect.ShowToast(
                        error.message?.let(::verbatim) ?: uiText(Res.string.msg_the_other_computer_refused_that_power),
                    ),
                )
            }
    }
}
