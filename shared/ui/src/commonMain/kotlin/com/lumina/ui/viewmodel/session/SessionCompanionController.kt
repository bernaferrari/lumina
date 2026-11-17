package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.companionDeckLayout
import com.lumina.domain.repository.ConfigRepository
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionActionKind
import com.lumina.engine.protocol.DesktopCompanionAsset
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.UnavailableProtocolOperation
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_action_cancelled
import com.lumina.ui.res.msg_couldn_t_save_the_notification_setting
import com.lumina.ui.res.msg_preview_is_no_longer_available_on
import com.lumina.ui.res.msg_preview_is_unavailable
import com.lumina.ui.res.msg_screen_sharing_could_not_be_changed
import com.lumina.ui.res.msg_sending_2
import com.lumina.ui.res.msg_the_focused_window_changed_try_again
import com.lumina.ui.res.msg_waiting_for_desktop
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.classifyConnectionError
import com.lumina.ui.viewmodel.connectionErrorText
import com.lumina.ui.viewmodel.withNotificationContentConsent
import com.lumina.ui.viewmodel.withoutNotificationContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * The desktop companion deck: the host's window/workspace snapshot, actions on
 * it, the focused-window preview, native screen sharing on/off and the
 * notification consent settings. Every request is scoped to the engine and
 * computer it started on, so a late answer never lands on a replacement
 * session.
 */
internal class SessionCompanionController(
    private val host: SessionHost,
    private val runtime: SessionRuntime,
    private val attempts: SessionConnectionAttempts,
    private val configRepository: ConfigRepository,
    private val sessionConnect: SessionConnectCoordinator,
    private val videoHealth: SessionVideoHealthWatch,
    private val scheduleAutoReconnect: (String) -> Unit,
) {
    /** Serializes snapshot refreshes against actions; shared with session text delivery. */
    val requests = CompanionRequestGate()
    private var actionSequence = 0L
    private val actionPrefix = "ui-${kotlin.random.Random.nextLong().toString(16)}"
    private data class PendingOperation(
        val sequence: Long,
        val owner: ProtocolEngine,
        val generation: Long,
        val hostId: String,
        val action: DesktopCompanionAction,
        val before: DesktopCompanionSnapshot?,
    )
    private var pendingOperation: PendingOperation? = null
    private var feedbackDismissJob: Job? = null
    private var previewSequence = 0L
    private var nativeMediaSequence = 0L

    /** Keeps the deck's per-computer preferences and notification consent in step with the saved config. */
    fun start() {
        runtime.scope.launch {
            configRepository.observeConfig().collectLatest { config ->
                host.intent {
                    reduce {
                        // Content consent (N06) is per-computer: re-derive it for the
                        // current host, and clear bodies already in state the moment
                        // consent goes away — the config flip and the session's own
                        // toggle both land here.
                        val contentEnabled = config.viewer.notificationContentHosts.contains(state.connection.hostId)
                        state.copy(
                            display = state.display.copy(
                                smoothScaling = config.viewer.smoothScaling,
                            ),
                            companion = state.companion.copy(
                                companionFavorites = config.viewer.companionFavorites[state.connection.hostId].orEmpty(),
                                companionDeckLayout = config.viewer.companionDeckLayout(state.connection.hostId),
                                notificationContentEnabled = contentEnabled,
                                companionSnapshot = if (contentEnabled) {
                                    state.companion.companionSnapshot
                                } else {
                                    state.companion.companionSnapshot?.withoutNotificationContent()
                                },
                            ),
                        )
                    }
                }
            }
        }
    }

    /** A new connect attempt invalidates any in-flight screen-sharing change. */
    fun invalidateNativeMediaChange() {
        ++nativeMediaSequence
    }

    fun toggleDeck() = host.intent {
        if (state.connection.browserScreenViewOnly) return@intent
        val willOpen = !state.companion.companionDeckVisible
        reduce {
            state.copy(
                companion = state.companion.copy(
                    companionDeckVisible = !state.companion.companionDeckVisible,
                ),
            )
        }
        if (willOpen) refreshDesktopCompanion()
    }

    fun openDeck() = host.intent {
        if (state.connection.browserScreenViewOnly) return@intent
        reduce {
            state.copy(
                companion = state.companion.copy(
                    companionDeckVisible = true,
                ),
            )
        }
        refreshDesktopCompanion()
    }

    fun closeDeck() = host.intent {
        reduce {
            state.copy(
                companion = state.companion.copy(
                    companionDeckVisible = false,
                ),
            )
        }
    }

    fun undoDesktopMove() = host.intent {
        state.companion.companionFeedback?.validUndo(state.companion.companionSnapshot)?.let { invokeDesktopAction(it) }
    }

    fun refreshDesktopCompanion() = host.intent {
        if (state.connection.browserScreenViewOnly) return@intent
        val activeEngine = runtime.engine ?: return@intent
        val hostId = state.connection.hostId
        val generation = activeEngine.sessionGeneration
        fun isCurrent() = !runtime.closed &&
            runtime.engine === activeEngine &&
            activeEngine.sessionGeneration == generation &&
            state.connection.hostId == hostId &&
            state.connection.connectionStatus == ConnectionStatus.CONNECTED
        if (!isCurrent()) return@intent
        requests.refresh {
            if (!isCurrent()) return@refresh
            reduce {
                if (isCurrent()) {
                    state.copy(
                        companion = state.companion.copy(
                            companionLoading = true,
                        ),
                    )
                } else {
                    state
                }
            }
            try {
                val result = activeEngine.fetchDesktopCompanion()
                if (!isCurrent()) return@refresh
                result.onSuccess { snapshot ->
                    val pending = pendingOperation?.takeIf {
                        it.sequence == actionSequence &&
                            it.owner === activeEngine &&
                            it.hostId == hostId &&
                            it.generation == activeEngine.sessionGeneration
                    }
                    val operation = snapshot.operation
                    val finished = pending?.takeIf {
                        operation?.actionId == it.action.actionId &&
                            operation?.status?.lowercase() in
                            setOf("failed", "error", "succeeded", "success", "completed", "complete", "applied")
                    }
                    val terminalFeedback = finished?.let { completed ->
                        companionActionFeedback(completed.action, completed.before, snapshot).takeUnless {
                            // Launch acceptance already returned to the desktop. A later
                            // successful exit adds no new information; failures still matter.
                            it.dismissMenu && !it.failed
                        }
                    }
                    if (finished != null) pendingOperation = null
                    reduce {
                        if (isCurrent()) {
                            state.copy(
                                companion = state.companion.copy(
                                    companionSnapshot = snapshot.withNotificationContentConsent(state.companion.notificationContentEnabled),
                                    companionErrorMessage = null,
                                    companionFeedback = if (finished != null && finished.sequence == actionSequence) {
                                        terminalFeedback ?: state.companion.companionFeedback
                                    } else {
                                        state.companion.companionFeedback
                                    },
                                ),
                            )
                        } else {
                            state
                        }
                    }
                    if (finished != null && terminalFeedback != null) dismissFinishedFeedback(finished.sequence, activeEngine, hostId)
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                    // Host wording feeds the reconnect policy and the friendly mapping; it is never shown as is.
                    val message = error.message ?: "Desktop companion is unavailable."
                    val config = configRepository.getConfig()
                    val shouldReconnect =
                        isCurrent() &&
                            runtime.companionSession &&
                            config.app.autoReconnectSessions &&
                            sessionConnect.isTransientDisconnect(message) &&
                            attempts.autoReconnectJob?.isActive != true
                    if (shouldReconnect) {
                        // A companion request timeout usually means the control
                        // stream died while the media session still looked alive.
                        // Re-enter the normal reconnect path so a restarted host
                        // can recover without leaving the deck permanently disabled.
                        val connectionMessage = classifyConnectionError(error, activeEngine.transport)
                        reduce {
                            if (isCurrent()) {
                                state.copy(
                                    connection = state.connection.copy(
                                        connectionStatus = ConnectionStatus.RECONNECTING,
                                        errorMessage = connectionErrorText(connectionMessage),
                                    ),
                                    companion = state.companion.copy(
                                        companionErrorMessage = null,
                                        companionLoading = false,
                                    ),
                                )
                            } else {
                                state
                            }
                        }
                        if (runtime.engine === activeEngine &&
                            state.connection.hostId == hostId &&
                            state.connection.connectionStatus == ConnectionStatus.RECONNECTING
                        ) {
                            scheduleAutoReconnect(connectionMessage)
                        }
                    } else {
                        val shown = friendlyCompanionError(message)
                        reduce {
                            if (isCurrent()) {
                                state.copy(
                                    companion = state.companion.copy(
                                        companionErrorMessage = shown,
                                    ),
                                )
                            } else {
                                state
                            }
                        }
                    }
                }
            } finally {
                reduce {
                    if (isCurrent()) {
                        state.copy(
                            companion = state.companion.copy(
                                companionLoading = false,
                            ),
                        )
                    } else {
                        state
                    }
                }
            }
        }
    }

    /** Decorative reads stay outside Orbit's action feedback and control queue. */
    fun iconLoader(): (suspend (List<String>) -> Result<List<DesktopCompanionAsset>>)? {
        val active = runtime.engine ?: return null
        val generation = active.sessionGeneration
        fun current() = runtime.engine === active && active.isConnected && active.sessionGeneration == generation
        return { hashes ->
            if (!current()) {
                Result.failure(UnavailableProtocolOperation("The session connection is unavailable."))
            } else {
                val result = active.loadCompanionIcons(hashes)
                if (current()) {
                    result
                } else {
                    Result.failure(UnavailableProtocolOperation("The session connection is unavailable."))
                }
            }
        }
    }

    fun invokeDesktopAction(action: DesktopCompanionAction) = host.intent {
        val activeEngine = runtime.engine ?: return@intent
        val hostId = state.connection.hostId
        val generation = activeEngine.sessionGeneration
        fun isCurrent() = !runtime.closed &&
            runtime.engine === activeEngine &&
            activeEngine.sessionGeneration == generation &&
            state.connection.hostId == hostId &&
            state.connection.connectionStatus == ConnectionStatus.CONNECTED
        fun canInvoke() = isCurrent() &&
            !state.input.watchOnlyMode &&
            state.companion.companionErrorMessage == null &&
            state.companion.companionSnapshot?.supported == true
        if (!canInvoke()) return@intent
        val sequence = ++actionSequence
        pendingOperation = null
        feedbackDismissJob?.cancel()
        reduce {
            state.copy(
                companion = state.companion.copy(
                    companionFeedback = CompanionActionFeedback(uiText(Res.string.msg_waiting_for_desktop), pending = true),
                ),
            )
        }
        // Orbit intents can overlap at suspension points. Wait for an in-flight
        // snapshot instead of silently discarding a tap on an enabled control.
        requests.action {
            if (!canInvoke()) {
                reduce {
                    if (isCurrent() &&
                        sequence == actionSequence
                    ) {
                        state.copy(
                            companion = state.companion.copy(
                                companionFeedback = CompanionActionFeedback(uiText(Res.string.msg_action_cancelled)),
                            ),
                        )
                    } else {
                        state
                    }
                }
                dismissFinishedFeedback(sequence, activeEngine, hostId)
                return@action
            }
            val before = state.companion.companionSnapshot
            val resolvedAction = action.withWorkspaceTarget(before)
            // Every mutating action is scoped to the exact desktop snapshot the
            // user acted on. The host can then reject a stale target instead of
            // applying a gesture to a replacement window/workspace.
            val scoped = when {
                resolvedAction.revisionToken != null -> resolvedAction
                resolvedAction.type in ADDRESS_CHECKED_ACTIONS -> resolvedAction
                else -> resolvedAction.scopedTo(before ?: return@action)
            }
            val request = scoped.copy(actionId = action.actionId ?: "$actionPrefix-$sequence")
            reduce {
                if (isCurrent()) {
                    state.copy(
                        companion = state.companion.copy(
                            companionLoading = true,
                            companionFeedback = if (sequence ==
                                actionSequence
                            ) {
                                CompanionActionFeedback(uiText(Res.string.msg_sending_2), pending = true)
                            } else {
                                state.companion.companionFeedback
                            },
                        ),
                    )
                } else {
                    state
                }
            }
            try {
                val result = activeEngine.invokeDesktopAction(request)
                if (!isCurrent()) return@action
                result.onSuccess { snapshot ->
                    // An updated host echoes the accepted action ID. Only that
                    // operation may later replace this action's feedback. Older
                    // hosts still show immediate acceptance without claiming a
                    // terminal outcome from an uncorrelated polling snapshot.
                    if (sequence == actionSequence &&
                        snapshot.operation?.actionId == request.actionId &&
                        snapshot.operation?.status?.lowercase() in setOf("running", "pending", "started")
                    ) {
                        pendingOperation = PendingOperation(sequence, activeEngine, generation, hostId, request, before)
                    }
                    reduce {
                        if (isCurrent()) {
                            state.copy(
                                companion = state.companion.copy(
                                    companionSnapshot = snapshot.withNotificationContentConsent(state.companion.notificationContentEnabled),
                                    companionErrorMessage = null,
                                    companionFeedback = if (sequence ==
                                        actionSequence
                                    ) {
                                        companionActionFeedback(request, before, snapshot)
                                    } else {
                                        state.companion.companionFeedback
                                    },
                                ),
                            )
                        } else {
                            state
                        }
                    }
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                    val failure = companionActionFailure(request, error, activeEngine.isConnected)
                    // A stale refusal means our picture of the desktop is behind: catch up now,
                    // so the very next try works without the person having to do anything else.
                    if (error.isStaleDesktop() || request.kind == DesktopCompanionActionKind.WORKSPACE_LAYOUT) {
                        refreshDesktopCompanion()
                    }
                    reduce {
                        if (isCurrent()) {
                            state.copy(
                                companion = state.companion.copy(
                                    companionErrorMessage = failure.availabilityError ?: state.companion.companionErrorMessage,
                                    companionFeedback = if (sequence ==
                                        actionSequence
                                    ) {
                                        failure.feedback
                                    } else {
                                        state.companion.companionFeedback
                                    },
                                ),
                            )
                        } else {
                            state
                        }
                    }
                }
            } finally {
                reduce {
                    if (isCurrent()) {
                        state.copy(
                            companion = state.companion.copy(
                                companionLoading = false,
                            ),
                        )
                    } else {
                        state
                    }
                }
                dismissFinishedFeedback(sequence, activeEngine, hostId)
            }
        }
    }

    fun dismissActionFeedback() = host.intent {
        feedbackDismissJob?.cancel()
        reduce { state.copy(companion = state.companion.copy(companionFeedback = null)) }
    }

    /** A stale timer must never clear a newer action, another host, or a replacement session. */
    private fun dismissFinishedFeedback(sequence: Long, owner: ProtocolEngine, hostId: String) {
        if (sequence != actionSequence) return
        val feedback = host.container.stateFlow.value.companion.companionFeedback ?: return
        val generation = owner.sessionGeneration
        feedbackDismissJob?.cancel()
        feedbackDismissJob = runtime.scope.launch {
            delay(if (feedback.failed || feedback.undo != null) 8_000L else 4_000L)
            host.intent {
                if (runtime.closed ||
                    sequence != actionSequence ||
                    runtime.engine !== owner ||
                    owner.sessionGeneration != generation ||
                    state.connection.hostId != hostId
                ) {
                    return@intent
                }
                reduce {
                    if (state.companion.companionFeedback === feedback) {
                        state.copy(companion = state.companion.copy(companionFeedback = null))
                    } else {
                        state
                    }
                }
            }
        }
    }

    fun requestPreview() = host.intent {
        val activeEngine = runtime.engine ?: return@intent
        val snapshot = state.companion.companionSnapshot ?: return@intent
        if (!snapshot.supported || "focused_preview" !in snapshot.capabilities) return@intent
        val address = snapshot.windows.firstOrNull { it.focused }?.address ?: return@intent
        if (state.connection.connectionStatus != ConnectionStatus.CONNECTED) return@intent
        val sequence = ++previewSequence
        fun isCurrent() = runtime.engine === activeEngine &&
            sequence == previewSequence &&
            state.connection.connectionStatus == ConnectionStatus.CONNECTED
        reduce {
            state.copy(
                companion = state.companion.copy(
                    companionPreviewLoading = true,
                    companionPreviewError = null,
                ),
            )
        }
        requests.action {
            if (!isCurrent()) return@action
            try {
                if (state.companion.companionSnapshot?.supported != true ||
                    "focused_preview" !in state.companion.companionSnapshot!!.capabilities
                ) {
                    reduce {
                        state.copy(
                            companion = state.companion.copy(
                                companionPreviewError = uiText(Res.string.msg_preview_is_no_longer_available_on),
                            ),
                        )
                    }
                    return@action
                }
                val currentSnapshot = state.companion.companionSnapshot ?: return@action
                val request = DesktopCompanionAction("focused_preview", address).scopedTo(currentSnapshot)
                val result = activeEngine.invokeDesktopAction(request)
                if (!isCurrent()) return@action
                result.onSuccess { snapshot ->
                    val preview = snapshot.focusedPreview
                    val sameWindow = preview?.status != "ready" ||
                        (
                            preview.windowAddress == address &&
                                snapshot.windows.any { it.address == address && it.focused }
                            )
                    reduce {
                        if (isCurrent()) {
                            state.copy(
                                companion = state.companion.copy(
                                    companionSnapshot = snapshot.withNotificationContentConsent(state.companion.notificationContentEnabled),
                                    companionPreview = preview.takeIf { sameWindow },
                                    companionPreviewError = if (!sameWindow) {
                                        uiText(
                                            Res.string.msg_the_focused_window_changed_try_again,
                                        )
                                    } else {
                                        null
                                    },
                                ),
                            )
                        } else {
                            state
                        }
                    }
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                    reduce {
                        if (isCurrent()) {
                            state.copy(
                                companion = state.companion.copy(
                                    companionPreviewError = error.message?.let(::verbatim) ?: uiText(Res.string.msg_preview_is_unavailable),
                                ),
                            )
                        } else {
                            state
                        }
                    }
                }
            } finally {
                reduce {
                    if (isCurrent()) {
                        state.copy(
                            companion = state.companion.copy(
                                companionPreviewLoading = false,
                            ),
                        )
                    } else {
                        state
                    }
                }
            }
        }
    }

    fun setDesktopVideoEnabled(enabled: Boolean) = host.intent {
        if (!state.connection.nativeVideoSession ||
            state.connection.connectionStatus != ConnectionStatus.CONNECTED ||
            state.video.nativeVideoChanging
        ) {
            return@intent
        }
        val activeEngine = runtime.engine ?: return@intent
        val sequence = ++nativeMediaSequence
        fun isCurrent() = runtime.engine === activeEngine &&
            sequence == nativeMediaSequence &&
            state.connection.connectionStatus == ConnectionStatus.CONNECTED
        reduce {
            state.copy(
                video = state.video.copy(
                    nativeVideoChanging = true,
                    nativeVideoError = null,
                ),
            )
        }
        activeEngine.setDesktopVideoEnabled(enabled)
            .onSuccess {
                if (!isCurrent()) return@onSuccess
                if (enabled) videoHealth.rearmNativePath()
                // The engine verified the media acknowledgment. Preserve the
                // desktop metadata instead of requesting it again on a toggle.
                reduce {
                    state.copy(
                        companion = state.companion.copy(
                            companionSnapshot = state.companion.companionSnapshot?.copy(videoEnabled = enabled),
                            companionErrorMessage = null,
                        ),
                        video = state.video.copy(
                            nativeVideoEnabled = enabled,
                            nativeVideoChanging = false,
                            nativeVideoError = null,
                        ),
                    )
                }
            }
            .onFailure { error ->
                if (error is CancellationException) throw error
                if (isCurrent()) {
                    reduce {
                        state.copy(
                            video = state.video.copy(
                                nativeVideoChanging = false,
                                nativeVideoError =
                                error.message?.let(::verbatim) ?: uiText(Res.string.msg_screen_sharing_could_not_be_changed),
                            ),
                        )
                    }
                }
            }
    }

    /**
     * Consent for host-notification banner popups; the quiet indicator and inbox stay either way (RVW-W).
     */
    fun setNotificationBanners(enabled: Boolean) = host.intent {
        try {
            configRepository.updateConfig { config ->
                config.copy(app = config.app.copy(notificationBanners = enabled))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_couldn_t_save_the_notification_setting)))
        }
    }

    /**
     * Per-computer consent for reading host-notification CONTENT (N06): bodies
     * are stripped client-side unless the user opted in for this computer.
     * The count and provider availability stay either way.
     */
    fun setNotificationContent(enabled: Boolean) = host.intent {
        val hostId = state.connection.hostId
        if (hostId.isBlank()) return@intent
        try {
            configRepository.updateConfig { config ->
                val hosts = config.viewer.notificationContentHosts.toMutableSet()
                if (enabled) hosts += hostId else hosts -= hostId
                config.copy(viewer = config.viewer.copy(notificationContentHosts = hosts))
            }
            // The toggle takes effect at once: bodies already received leave the
            // state here rather than waiting for the config collector's pass,
            // and the HOST stops transmitting them from the next request on.
            runtime.engine?.setNotificationContentSubscription(enabled)
            reduce {
                state.copy(
                    companion = state.companion.copy(
                        notificationContentEnabled = enabled,
                        companionSnapshot = state.companion.companionSnapshot?.withNotificationContentConsent(enabled),
                    ),
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_couldn_t_save_the_notification_setting)))
        }
    }
}
