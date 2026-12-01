package com.lumina.ui.viewmodel.session

import com.lumina.domain.coroutines.suspendRunCatching
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.security.SessionPermissions
import com.lumina.domain.security.allowsInput
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.PermissionScope
import com.lumina.engine.protocol.RemoteCursor
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.engine.sunshine.SunshineStreamController
import com.lumina.engine.sunshine.SunshineStreamPhase
import com.lumina.eventlog.InteractionLogger
import com.lumina.ui.components.RemoteSpecialKey
import com.lumina.ui.components.RemoteTextDeliveryMode
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_couldn_t_send_text
import com.lumina.ui.res.msg_input_couldn_t_reach_the_computer
import com.lumina.ui.res.msg_input_outcome_uncertain
import com.lumina.ui.res.msg_pasted_to_remote
import com.lumina.ui.res.msg_sent_to_remote
import com.lumina.ui.res.msg_the_text_could_not_be_encoded
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import com.lumina.ui.viewmodel.PendingPermissionRequest
import com.lumina.ui.viewmodel.SessionSideEffect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Everything the viewer sends to drive the remote computer — keys, text,
 * pointer, scroll — plus the input surfaces (keyboard/Touch Bar sheets) and
 * the viewer's permission profile. Every sender re-checks the live session
 * (connected, foreground, not watch-only, permitted) inside its intent.
 */
internal class SessionInputController(
    private val host: SessionHost,
    private val runtime: SessionRuntime,
    private val sessionInput: SessionInputActions,
    private val sessionMedia: SessionMediaServices,
    private val interactionLogger: InteractionLogger,
    private val sunshineStreamController: SunshineStreamController,
    private val channels: SessionStreamChannels,
) {
    val pointerController = SessionPointerController()

    /**
     * The ONE session-owned literal input dispatcher: every literal sender
     * (remote hardware keys, gestures, chords, key accessories, text
     * submissions) funnels here, and the route is chosen once per batch from
     * live state — streaming Sunshine, else the session connection, else an
     * explicit failure. The dispatcher's EXCLUSIVE INPUT TRANSACTION
     * serializes the whole mutable path (route selection, cleanup sweep,
     * ledger planning, delivery await, commit), re-checking permission and
     * route availability after the boundary is acquired; teardown/close/revocation
     * paths never acquire that boundary, so emergency closure cannot block
     * behind a stalled delivery.
     */
    private val literalInputDispatcher = SessionLiteralInputDispatcher(
        sunshineRoute = {
            sunshineStreamController.state.value
                .takeIf { it.phase == SunshineStreamPhase.STREAMING }
                ?.let { SunshineLiteralRoute(it.sessionGeneration, sunshineStreamController) }
        },
        deliverOverSunshineStream = { events, sessionGeneration ->
            sunshineStreamController.sendInputsAwaitingDelivery(events, onlySessionGeneration = sessionGeneration)
        },
        activeEngine = { runtime.engine },
        reverseScroll = { host.container.stateFlow.value.input.reverseScroll },
        inputPermitted = {
            // Re-checked under the transaction boundary: the batch may have
            // queued behind a stalled earlier dispatch while the viewer's
            // input rights or the connection went away.
            val current = host.container.stateFlow.value
            !runtime.sessionBackgrounded &&
                current.connection.connectionStatus == ConnectionStatus.CONNECTED &&
                current.input.permissions.allowsInput() &&
                !current.input.watchOnlyMode
        },
        heldStateHandoff = { handoff ->
            // Diagnostics only: an unconfirmed handoff means the old route
            // was unreachable and its teardown owns the release — surfaced
            // here instead of being claimed as a clean switch.
            interactionLogger.action(
                "session.input",
                "route_handoff",
                mapOf(
                    "route" to handoff.route.name,
                    "releases" to handoff.releases.size.toString(),
                    "confirmed" to handoff.confirmed.toString(),
                ) + (handoff.reason?.let { mapOf("reason" to it) } ?: emptyMap()),
            )
        },
    )

    private fun inputIntent(block: suspend SessionSyntax.(Long?) -> Unit) =
        runtime.engine?.presentedFrameTimestampUs.let { stamp -> host.intent { block(stamp) } }

    /** Releases held keys and modifiers the moment input stops being allowed. */
    fun start() {
        runtime.scope.launch {
            host.container.stateFlow
                .map {
                    it.connection.connectionStatus == ConnectionStatus.CONNECTED &&
                        it.input.permissions.allowsInput() &&
                        !it.input.watchOnlyMode
                }
                .distinctUntilChanged()
                .collect { allowed ->
                    if (!allowed) {
                        flushRemoteModifiers().join()
                        literalInputDispatcher.releaseHeld()
                    }
                }
        }
    }

    suspend fun releaseHeld() = literalInputDispatcher.releaseHeld()

    private fun SessionSyntax.keyInputBlocked() =
        runtime.sessionBackgrounded || state.connection.connectionStatus != ConnectionStatus.CONNECTED || state.input.watchOnlyMode

    fun sendRemoteSpecialKey(key: RemoteSpecialKey) = host.intent {
        if (keyInputBlocked()) return@intent
        sessionInput.sendSpecialKey(runtime.engine, key, state.connection.isVncSession, state.input.permissions)
    }

    fun sendRemoteKey(keyCode: Int) = host.intent {
        if (keyInputBlocked()) return@intent
        sessionInput.sendKeyCode(runtime.engine, keyCode, state.connection.isVncSession, state.input.permissions)
    }

    fun sendRemoteKeyDown(keyCode: Int, nowMs: Long) = host.intent {
        if (keyInputBlocked()) return@intent
        sessionInput.sendKeyDown(runtime.engine, keyCode, nowMs, state.input.permissions)
    }

    fun sendRemoteKeyUp(keyCode: Int) = host.intent {
        if (keyInputBlocked()) return@intent
        sessionInput.sendKeyUp(runtime.engine, keyCode, state.input.permissions)
    }

    fun pollRemoteKeyRepeat(nowMs: Long) = host.intent {
        if (keyInputBlocked()) return@intent
        sessionInput.pollKeyRepeat(runtime.engine, nowMs, state.input.permissions)
    }

    fun flushRemoteModifiers() = host.intent {
        sessionInput.flushModifiers(runtime.engine)
    }

    fun sendImeCommit(text: String) = host.intent {
        if (keyInputBlocked() || text.isEmpty()) return@intent
        sessionInput.sendImeCommit(runtime.engine, text, state.input.permissions)
    }

    fun sendRemoteInput(event: InputEvent) = inputIntent { stamp ->
        if (keyInputBlocked()) return@inputIntent
        sessionInput.sendEvent(runtime.engine, event, state.input.permissions, stamp)
    }

    fun reportCursor(x: Float, y: Float, active: Boolean) = host.intent {
        if (!state.media.collaborationEnabled) return@intent
        sessionMedia.sendCollabCursor(runtime.engine, x, y, active)
    }

    /**
     * Toggle a single flag on the viewer-side permission profile (Settings).
     * Watch-only is owned by the feature controller; while active the fine-grained
     * toggles are disabled in the UI.
     */
    fun updatePermission(transform: (SessionPermissions) -> SessionPermissions) = host.intent {
        if (state.connection.browserScreenViewOnly || state.input.watchOnlyMode) return@intent
        reduce {
            state.copy(
                input = state.input.copy(
                    permissions = transform(state.input.permissions),
                ),
            )
        }
    }

    /**
     * Host: respond to an interactive permission request from a viewer. An
     * "always" grant is recorded on the live permission profile for the rest of
     * the session; the dialog is dismissed either way and the decision is sent
     * back over the control channel.
     */
    fun respondToPermissionRequest(granted: Boolean, always: Boolean) = host.intent {
        if (state.connection.browserScreenViewOnly) return@intent
        val pending = state.input.pendingPermissionRequest
        reduce {
            val perms =
                if (pending != null && granted && always) {
                    state.input.permissions.withGrant(pending.action, always = true)
                } else {
                    state.input.permissions
                }
            state.copy(
                input = state.input.copy(
                    permissions = perms,
                    pendingPermissionRequest = null,
                ),
            )
        }
        if (pending != null) {
            val action = pending.action
            runtime.scope.launch {
                suspendRunCatching {
                    runtime.engine?.sendPermissionResponse(
                        action = action,
                        granted = granted,
                        scope = if (always) PermissionScope.ALWAYS else PermissionScope.ONCE,
                    )
                }
            }
        }
    }

    /** Surface a viewer's permission request to the host UI for a decision. */
    fun showPermissionRequest(action: String, reason: String, requestId: String) = host.intent {
        if (state.connection.browserScreenViewOnly) return@intent
        reduce {
            state.copy(
                input = state.input.copy(
                    pendingPermissionRequest = PendingPermissionRequest(action, reason, requestId),
                ),
            )
        }
    }

    /** Viewer: request an action the current profile denies. */
    fun requestPermission(action: String, reason: String) {
        if (host.container.stateFlow.value.connection.browserScreenViewOnly) return
        runtime.scope.launch {
            suspendRunCatching { runtime.engine?.sendPermissionRequest(action, reason) }
        }
    }

    /**
     * Literal keyboard/pointer input from the fine-control remote — the ONE
     * session-owned dispatch entry every literal sender calls (hardware keys,
     * gestures, chords, key accessories). The route is chosen once per batch
     * from live state in [dispatchLiteralInput]: a live Sunshine stream carries
     * the batch on its own connection, otherwise the events travel the
     * session's authenticated connection (MSG_INPUT) with the video fully
     * stopped. The composition-time gate only enables/disables the remote UI;
     * it never decides the route, so a held chord that hands off between
     * transports mid-press still lands whole on each side. Concurrent
     * senders serialize inside the dispatcher's exclusive input transaction,
     * so overlapping intents can never interleave one batch's planning with
     * another's commit. A failed dispatch updates the ONE consolidated
     * interruption line in the session state (never a stack of per-batch
     * toasts): the per-batch reason stays reachable behind Details.
     */
    fun sendLiteralInput(events: List<SunshineInputEvent>) = inputIntent { stamp ->
        if (events.isEmpty() ||
            state.connection.connectionStatus != ConnectionStatus.CONNECTED ||
            !state.input.permissions.allowsInput() ||
            (state.connection.sunshineOnly && sunshineStreamController.state.value.phase != SunshineStreamPhase.STREAMING)
        ) {
            return@inputIntent
        }
        deliverLiteralInput(events, presentedFrameUs = stamp)
    }

    private suspend fun SessionSyntax.deliverLiteralInput(
        events: List<SunshineInputEvent>,
        referenceSize: LiteralInputReferenceSize? = null,
        presentedFrameUs: Long? = runtime.engine?.presentedFrameTimestampUs,
    ) {
        // A move-only batch is a transient pointer sample (e.g. a hover over
        // the remote picture while the connection is down): its failure loses
        // nothing the user owns — the next move supersedes it — so it never
        // raises the interruption line. Keys, clicks, scroll and text do.
        val transient = events.isTransientPointerSample
        when (val dispatch = dispatchLiteralInput(events, referenceSize, presentedFrameUs)) {
            is LiteralInputDispatch.Failed -> if (!transient) {
                recordLiteralInputInterruption(uiText(Res.string.msg_input_couldn_t_reach_the_computer, dispatch.reason))
            }

            is LiteralInputDispatch.PartialSend -> if (!transient) {
                recordLiteralInputInterruption(
                    uiText(Res.string.msg_input_outcome_uncertain, dispatch.delivered, events.size, dispatch.reason),
                )
            }

            is LiteralInputDispatch.Sent -> Unit
        }
    }

    /** Append one interrupted batch to the consolidated line — one state, updated, never N toasts. */
    private suspend fun SessionSyntax.recordLiteralInputInterruption(detail: UiText) {
        reduce {
            state.copy(
                input = state.input.copy(
                    literalInputInterruption = state.input.literalInputInterruption.recordInterruption(detail),
                ),
            )
        }
    }

    /** The user acknowledges the interruption line; the diagnostics history goes with it. */
    fun dismissLiteralInputInterruption() = host.intent {
        if (state.input.literalInputInterruption != null) {
            reduce {
                state.copy(
                    input = state.input.copy(
                        literalInputInterruption = null,
                    ),
                )
            }
        }
    }

    /**
     * One literal dispatch for every caller, serialized inside the
     * dispatcher's exclusive input transaction. The route is decided once per
     * batch from live state — re-read AFTER the transaction boundary is
     * acquired — and the outcome is explicit: null is never used, so a
     * route-loss race reports failure instead of quiet success.
     */
    suspend fun dispatchLiteralInput(
        events: List<SunshineInputEvent>,
        referenceSize: LiteralInputReferenceSize? = null,
        presentedFrameUs: Long? = runtime.engine?.presentedFrameTimestampUs,
    ): LiteralInputDispatch {
        val current = host.container.stateFlow.value
        val reference =
            referenceSize
                ?: literalInputReferenceSize(
                    current.companion.companionSnapshot,
                    current.display.displays,
                    current.display.selectedDisplayIndex,
                )
        // The docked trackpad moves the same one pointer, and like Chrome Remote Desktop the
        // picture draws it (and the zoomed camera centres on it) where the finger just put it,
        // at the touch screen's rate, before the move has even left. Waiting for the computer's
        // report drew it a round trip late at video rate: a trail of ghost pointers.
        predictLocalPointer(events, reference)
        return literalInputDispatcher.dispatch(events, reference, presentedFrameUs)
    }

    /**
     * A new stroke (on either trackpad) starts from where the computer really has its pointer,
     * so a move that never arrived, or the computer's own mouse, can't leave the two apart.
     */
    private fun anchorStrokeToRealPointer() {
        if (!pointerController.idle()) return
        channels.remoteCursor.value?.takeIf { it.visible && it.x in 0f..1f && it.y in 0f..1f }?.let { real ->
            literalInputDispatcher.followRealPointer(real.x, real.y)
            pointerController.move(real.x, real.y)
        }
    }

    private fun predictLocalPointer(events: List<SunshineInputEvent>, reference: LiteralInputReferenceSize) {
        if (reference.width <= 1 || reference.height <= 1) return
        var moved = false
        anchorStrokeToRealPointer()
        // Mid-stroke, from the last prediction, not the dispatcher's cursor: moves still queued
        // behind an earlier delivery haven't reached it yet.
        var x = pointerController.position.value.x
        var y = pointerController.position.value.y
        for (event in events) {
            when (event) {
                is SunshineInputEvent.MoveAbsolute -> {
                    x = event.x
                    y = event.y
                    moved = true
                }
                is SunshineInputEvent.MoveRelative -> {
                    x += event.dx / (reference.width - 1)
                    y += event.dy / (reference.height - 1)
                    moved = true
                }
                else -> Unit
            }
        }
        if (moved) pointerController.moveLocally(x.coerceIn(0f, 1f), y.coerceIn(0f, 1f))
    }

    private suspend fun SessionSyntax.sendVideoPointerBatch(
        x: Float,
        y: Float,
        stamp: Long?,
        edges: List<SunshineInputEvent> = emptyList(),
    ) {
        if (state.connection.connectionStatus != ConnectionStatus.CONNECTED ||
            state.input.watchOnlyMode ||
            !state.input.permissions.allowsInput()
        ) {
            return
        }
        val frame = channels.currentFrame ?: return
        if (frame.width <= 0 || frame.height <= 0 || !x.isFinite() || !y.isFinite()) return
        deliverLiteralInput(
            listOf(SunshineInputEvent.MoveAbsolute(x.coerceIn(0f, 1f), y.coerceIn(0f, 1f))) + edges,
            LiteralInputReferenceSize(frame.width, frame.height),
            stamp,
        )
    }

    fun sendAbsoluteTap(normalizedX: Float, normalizedY: Float) = inputIntent { stamp ->
        sendVideoPointerBatch(
            normalizedX,
            normalizedY,
            stamp,
            listOf(SunshineInputEvent.Button(0, true), SunshineInputEvent.Button(0, false)),
        )
    }

    fun sendTrackpadTap() = inputIntent { stamp ->
        sendVideoPointerBatch(
            pointerController.position.value.x,
            pointerController.position.value.y,
            stamp,
            listOf(SunshineInputEvent.Button(0, true), SunshineInputEvent.Button(0, false)),
        )
    }

    fun sendTrackpadDrag(deltaX: Float, deltaY: Float, canvasWidth: Float, canvasHeight: Float) = inputIntent { stamp ->
        if (runtime.sessionBackgrounded ||
            state.connection.connectionStatus != ConnectionStatus.CONNECTED ||
            state.input.watchOnlyMode ||
            !state.input.permissions.allowsInput()
        ) {
            return@inputIntent
        }
        val frame = channels.currentFrame ?: return@inputIntent
        anchorStrokeToRealPointer()
        val event = pointerController.drag(deltaX, deltaY, canvasWidth, canvasHeight, frame) ?: return@inputIntent
        sessionInput.sendEvent(runtime.engine, event, state.input.permissions, stamp)
    }

    /**
     * One pointer, whoever moves it (as in Chrome Remote Desktop): when the computer's own
     * mouse moves and the phone's trackpad is idle, the phone's pointer jumps there, and the
     * next trackpad drag carries on from that spot.
     */
    fun followRealPointer(cursor: RemoteCursor) = host.intent {
        if (!cursor.visible || cursor.x !in 0f..1f || cursor.y !in 0f..1f) return@intent
        // The docked trackpad sends through the literal route; it starts from the real pointer too.
        literalInputDispatcher.followRealPointer(cursor.x, cursor.y)
        pointerController.followRemote(cursor.x, cursor.y)
    }

    fun sendAbsoluteMove(normalizedX: Float, normalizedY: Float) = inputIntent { stamp ->
        sendVideoPointerBatch(normalizedX, normalizedY, stamp)
    }

    fun sendAbsoluteButtonDown(normalizedX: Float, normalizedY: Float, button: Int) = inputIntent { stamp ->
        if (button !in 0..2) return@inputIntent
        sendVideoPointerBatch(normalizedX, normalizedY, stamp, listOf(SunshineInputEvent.Button(button, true)))
    }

    fun sendAbsoluteButtonUp(button: Int) = inputIntent { stamp ->
        if (button !in 0..2) return@inputIntent
        if (keyInputBlocked()) return@inputIntent
        val reference = channels.currentFrame?.let { LiteralInputReferenceSize(it.width, it.height) }
        deliverLiteralInput(listOf(SunshineInputEvent.Button(button, false)), reference, stamp)
    }

    fun sendRightClick(normalizedX: Float, normalizedY: Float) = inputIntent { stamp ->
        sendVideoPointerBatch(
            normalizedX,
            normalizedY,
            stamp,
            listOf(SunshineInputEvent.Button(1, true), SunshineInputEvent.Button(1, false)),
        )
    }

    fun sendMouseScroll(deltaX: Float, deltaY: Float) = inputIntent { stamp ->
        if (!deltaX.isFinite() ||
            !deltaY.isFinite() ||
            state.connection.connectionStatus != ConnectionStatus.CONNECTED ||
            state.input.watchOnlyMode ||
            deltaX == 0f &&
            deltaY == 0f
        ) {
            return@inputIntent
        }
        deliverLiteralInput(listOf(SunshineInputEvent.Scroll(deltaX, deltaY)), presentedFrameUs = stamp)
    }

    /** Explicit inline draft submission: validates and dispatches once, returning the user-facing failure. */
    suspend fun sendInlineDraft(text: String): UiText? {
        literalTextLimitReason(text)?.let { return it }
        if (!isValidSessionText(text)) return uiText(Res.string.msg_the_text_could_not_be_encoded)
        val current = host.container.stateFlow.value
        val foreground = runtime.foregroundLease()
        val engine = runtime.engine
        if (current.connection.connectionStatus != ConnectionStatus.CONNECTED ||
            current.input.watchOnlyMode ||
            !current.input.permissions.allowsInput() ||
            foreground == null
        ) {
            return uiText(Res.string.msg_couldn_t_send_text)
        }
        val owner = engine?.let { SessionEngineOwner(it, current.connection.hostId) }
        if (owner != null && !owner.isCurrent(runtime.engine, current.connection.hostId)) {
            return uiText(Res.string.msg_couldn_t_send_text)
        }
        val sunshineGeneration = sunshineStreamController.state.value
            .takeIf { it.phase == SunshineStreamPhase.STREAMING }
            ?.sessionGeneration
        val batch = listOf(SunshineInputEvent.Text(text))
        val sent = dispatchLiteralInput(batch)
        val replaced = owner != null && !owner.isCurrent(runtime.engine, current.connection.hostId)
        val sunshineReplaced = sunshineGeneration != null &&
            sunshineStreamController.state.value.sessionGeneration != sunshineGeneration
        return when (sent) {
            is LiteralInputDispatch.Sent ->
                if (replaced || sunshineReplaced || runtime.foregroundLease() !== foreground) {
                    uiText(Res.string.msg_input_outcome_uncertain, batch.size, batch.size, uiText(Res.string.msg_couldn_t_send_text))
                } else {
                    null
                }
            is LiteralInputDispatch.Failed -> sent.reason
            is LiteralInputDispatch.PartialSend -> uiText(Res.string.msg_input_outcome_uncertain, sent.delivered, batch.size, sent.reason)
        }
    }

    fun sendRemoteText(text: String, mode: RemoteTextDeliveryMode) = host.intent {
        if (state.connection.connectionStatus != ConnectionStatus.CONNECTED ||
            state.input.watchOnlyMode ||
            text.isEmpty()
        ) {
            return@intent
        }
        sessionInput
            .sendText(runtime.engine, text, mode, state.input.permissions)
            ?.onSuccess {
                postSideEffect(
                    SessionSideEffect.ShowToast(
                        when (mode) {
                            RemoteTextDeliveryMode.PASTE -> uiText(Res.string.msg_pasted_to_remote)
                            RemoteTextDeliveryMode.TYPE -> uiText(Res.string.msg_sent_to_remote)
                        },
                    ),
                )
            }?.onFailure { error ->
                postSideEffect(SessionSideEffect.ShowToast(error.message?.let(::verbatim) ?: uiText(Res.string.msg_couldn_t_send_text)))
            }
    }

    fun toggleKeyboardSheet() = host.intent {
        if (state.connection.browserScreenViewOnly) return@intent
        val visible = !state.input.keyboardSheetVisible
        interactionLogger.action("screen.session", if (visible) "keyboard.open" else "keyboard.close")
        reduce {
            state.copy(
                input = state.input.copy(
                    keyboardSheetVisible = visible,
                    touchBarSheetVisible = if (visible) false else state.input.touchBarSheetVisible,
                ),
            )
        }
    }

    fun closeKeyboardSheet() = host.intent {
        reduce {
            state.copy(
                input = state.input.copy(
                    keyboardSheetVisible = false,
                ),
            )
        }
    }

    fun toggleTouchBarSheet() = host.intent {
        if (!state.connection.macVncTarget) return@intent
        val visible = !state.input.touchBarSheetVisible
        interactionLogger.action("screen.session", if (visible) "touch_bar.open" else "touch_bar.close")
        reduce {
            state.copy(
                input = state.input.copy(
                    touchBarSheetVisible = visible,
                    keyboardSheetVisible = if (visible) false else state.input.keyboardSheetVisible,
                ),
            )
        }
    }

    fun closeTouchBarSheet() = host.intent {
        reduce {
            state.copy(
                input = state.input.copy(
                    touchBarSheetVisible = false,
                ),
            )
        }
    }
}
