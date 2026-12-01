package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.security.allowsInput
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionStaleDestinationException
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.ui.components.session.streamTextSubmission
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_no_destination_window_is_focused
import com.lumina.ui.res.msg_text_may_have_partially_applied
import com.lumina.ui.res.msg_that_message_is_no_longer_in
import com.lumina.ui.res.msg_the_connection_changed_while_this_text
import com.lumina.ui.res.msg_the_connection_changed_while_this_text_2
import com.lumina.ui.res.session_session_is_not_connected
import com.lumina.ui.res.msg_the_text_could_not_be_delivered
import com.lumina.ui.res.msg_the_text_could_not_be_encoded
import com.lumina.ui.res.msg_typing_is_not_allowed_in_this
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import com.lumina.ui.viewmodel.withNotificationContentConsent
import org.orbitmvi.orbit.OrbitContainerHost

/** A reserved text record settled because the session changed under it: keep the text, name the uncertainty. */
private val SESSION_CHANGED_BEFORE_SEND_REASON: UiText =
    uiText(Res.string.msg_the_connection_changed_while_this_text)
private val SESSION_CHANGED_DURING_SEND_REASON: UiText =
    uiText(Res.string.msg_the_connection_changed_while_this_text_2)

/** Owns reservation, destination binding and settlement of remote text deliveries.
 * All transitions use the session's serialized intent queue; engine identity is
 * read live so a reconnect cannot acknowledge a retired delivery.
 */
internal class SessionTextController(
    private val host: OrbitContainerHost<SessionUiState, SessionUiState, SessionSideEffect>,
    private val engine: () -> ProtocolEngine?,
    private val companionRequests: CompanionRequestGate,
    private val dispatchLiteralInput: suspend (List<SunshineInputEvent>) -> LiteralInputDispatch,
) {
    private var companionTextSequence = 0L

    /**
     * Submit composed remote text through the session-owned pending bookkeeping
     * (N03): the recovery record is RESERVED before the send — one atomic
     * check-and-reserve step inside a single serialized intent — and the
     * delivery result then transitions it. The companion route (`paste_text`)
     * is acknowledged by the host's operation-id echo; the literal route has
     * no application-level acknowledgment and stays sent-quiet — never shown
     * as a failure.
     *
     * The submission contract is reject-first and asynchronous: [onDecided]
     * receives null exactly once the record is RESERVED (the caller may clear
     * its draft then, and not before), or the actionable reason when NOTHING
     * was sent or recorded and the draft must survive. Every state-dependent
     * check — input permission, route limits (companion wire limit, literal
     * batch limit), destination binding, delivery-history capacity — runs
     * inside that one intent, so two racing submissions can never both pass
     * the capacity check and steal each other's slot, and a rejection never
     * clears the draft.
     */
    fun submitSessionText(target: String, text: String, onDecided: (UiText?) -> Unit) {
        if (text.isEmpty()) {
            onDecided(null)
            return
        }
        if (target.isBlank()) {
            onDecided(uiText(Res.string.msg_no_destination_window_is_focused))
            return
        }
        host.intent {
            if (!state.input.permissions.allowsInput()) {
                onDecided(uiText(Res.string.msg_typing_is_not_allowed_in_this))
                return@intent
            }
            val companionRoute = companionTextRouteAvailableIn(state)
            val limitReason = if (companionRoute) companionTextLimitReason(text) else literalTextLimitReason(text)
            if (limitReason != null) {
                onDecided(limitReason)
                return@intent
            }
            // Bind the paste to the focused-window identity the composer keyed
            // this draft by, so the host can refuse a stale destination instead
            // of delivering into whatever gained focus meanwhile. When the
            // composer target names a companion window that is NOT the focused
            // one anymore, REFUSE before accepting — never silently downgrade
            // a bound draft to an unbound paste. (The "desktop" target was
            // never bound to a window; it keeps the unbound behavior.)
            val snapshot = state.companion.companionSnapshot
            val focusedAddress = snapshot?.windows?.firstOrNull { it.focused }?.address
            val expectedTarget = focusedAddress?.takeIf { it == target }
            val expectedGeneration = expectedTarget?.let { snapshot.generation.takeIf { generation -> generation > 0 } }
            if (companionRoute && expectedTarget == null && target != DESKTOP_COMPOSER_TARGET) {
                onDecided(staleDestinationReason(focusedAddress))
                return@intent
            }
            // One atomic check-and-reserve inside this serialized intent: the
            // recovery slot exists BEFORE anything is sent and before the
            // composer is told it may clear the draft.
            val opId = "text-${++companionTextSequence}"
            val reservation = SessionTextSubmission(
                opId,
                text,
                if (companionRoute) SessionTextRoute.COMPANION else SessionTextRoute.LITERAL,
                SessionTextDeliveryState.Sending,
                expectedTarget,
                expectedGeneration,
            )
            when (val reserved = reserveTextSubmission(state.companion.companionTextSubmissions, target, reservation)) {
                is TextSubmissionReservation.Refused -> onDecided(reserved.reason)
                is TextSubmissionReservation.Reserved -> {
                    reduce {
                        state.copy(
                            companion = state.companion.copy(
                                companionTextSubmissions = reserved.records,
                            ),
                        )
                    }
                    onDecided(null)
                    if (companionRoute) {
                        deliverCompanionText(target, text, opId, expectedTarget, expectedGeneration)
                    } else {
                        deliverLiteralText(target, text, opId)
                    }
                }
            }
        }
    }

    /**
     * Retry/Send-again re-submits the recorded text with a NEW operation id,
     * bound to the record's CAPTURED destination identity — never silently
     * retargeted to the current focus. A record that was companion-target-
     * bound REFUSES when the companion route is unavailable (the destination
     * cannot be verified over the literal path, which would type into
     * whatever is focused NOW); "send to the focused window" is a separate
     * explicit action. Every refusal reports its reason through [onDecided]
     * and keeps the record untouched; a capacity refusal keeps it too, since
     * the replacement is reserved in the same serialized step that dismisses
     * the old record.
     */
    fun retrySessionText(target: String, opId: String, onDecided: (UiText?) -> Unit) {
        host.intent {
            val record = state.companion.companionTextSubmissions[target]?.firstOrNull { it.opId == opId }
            if (record == null) {
                onDecided(uiText(Res.string.msg_that_message_is_no_longer_in))
                return@intent
            }
            if (!state.input.permissions.allowsInput()) {
                onDecided(uiText(Res.string.msg_typing_is_not_allowed_in_this))
                return@intent
            }
            val companionRoute = companionTextRouteAvailableIn(state)
            val overCompanion = record.route == SessionTextRoute.COMPANION && companionRoute
            val rejection = when {
                record.route == SessionTextRoute.COMPANION && record.expectedTarget != null && !companionRoute ->
                    COMPANION_RETRY_ROUTE_UNAVAILABLE_REASON

                overCompanion -> companionTextLimitReason(record.text)
                else -> literalTextLimitReason(record.text)
            }
            if (rejection != null) {
                onDecided(rejection)
                return@intent
            }
            // The retry replaces its own record: dismissal, strict capacity
            // check and reservation happen inside this one serialized intent.
            val newOpId = "text-${++companionTextSequence}"
            val replacement = if (overCompanion) {
                record.copy(opId = newOpId, state = SessionTextDeliveryState.Sending)
            } else {
                SessionTextSubmission(newOpId, record.text, SessionTextRoute.LITERAL, SessionTextDeliveryState.Sending)
            }
            val afterRemoval = dismissTextSubmission(state.companion.companionTextSubmissions, target, opId)
            when (val reserved = reserveTextSubmission(afterRemoval, target, replacement)) {
                is TextSubmissionReservation.Refused -> onDecided(reserved.reason)
                is TextSubmissionReservation.Reserved -> {
                    reduce {
                        state.copy(
                            companion = state.companion.copy(
                                companionTextSubmissions = reserved.records,
                            ),
                        )
                    }
                    onDecided(null)
                    if (overCompanion) {
                        deliverCompanionText(target, record.text, newOpId, record.expectedTarget, record.expectedGeneration)
                    } else {
                        deliverLiteralText(target, record.text, newOpId)
                    }
                }
            }
        }
    }

    /**
     * The EXPLICIT unbound opt-in: send one record's text into whatever is
     * focused NOW, as a NEW unbound literal submission that replaces the
     * record it was launched from. Retry never takes this path implicitly —
     * a companion-bound record keeps its destination guarantee and refuses
     * instead — so this is the only way a captured destination is traded for
     * the current one, and the UI labels the action with that destination.
     */
    fun sendSessionTextToCurrentFocus(target: String, opId: String, onDecided: (UiText?) -> Unit) {
        host.intent {
            val record = state.companion.companionTextSubmissions[target]?.firstOrNull { it.opId == opId }
            if (record == null) {
                onDecided(uiText(Res.string.msg_that_message_is_no_longer_in))
                return@intent
            }
            val rejection = when {
                !state.input.permissions.allowsInput() -> uiText(Res.string.msg_typing_is_not_allowed_in_this)
                else -> literalTextLimitReason(record.text)
            }
            if (rejection != null) {
                onDecided(rejection)
                return@intent
            }
            val newOpId = "text-${++companionTextSequence}"
            val replacement = SessionTextSubmission(
                newOpId,
                record.text,
                SessionTextRoute.LITERAL,
                SessionTextDeliveryState.Sending,
            )
            val afterRemoval = dismissTextSubmission(state.companion.companionTextSubmissions, target, opId)
            when (val reserved = reserveTextSubmission(afterRemoval, target, replacement)) {
                is TextSubmissionReservation.Refused -> onDecided(reserved.reason)
                is TextSubmissionReservation.Reserved -> {
                    reduce {
                        state.copy(
                            companion = state.companion.copy(
                                companionTextSubmissions = reserved.records,
                            ),
                        )
                    }
                    onDecided(null)
                    deliverLiteralText(target, record.text, newOpId)
                }
            }
        }
    }

    /** Removes one submission record — Edit pulls its text back into the draft first. */
    fun dismissSessionText(target: String, opId: String) = host.intent {
        reduce {
            state.copy(
                companion = state.companion.copy(
                    companionTextSubmissions = dismissTextSubmission(state.companion.companionTextSubmissions, target, opId),
                    // Remembered (bounded) so a settle racing this dismissal can
                    // never resurrect what the user deliberately removed.
                    dismissedTextOpIds = (state.companion.dismissedTextOpIds + opId).toList().takeLast(32).toSet(),
                ),
            )
        }
    }

    private fun companionTextRouteAvailableIn(state: SessionUiState): Boolean =
        state.connection.connectionStatus == ConnectionStatus.CONNECTED &&
            !state.input.watchOnlyMode &&
            state.companion.companionErrorMessage == null &&
            state.companion.companionSnapshot?.supported == true &&
            "paste_text" in state.companion.companionSnapshot.capabilities

    private suspend fun org.orbitmvi.orbit.syntax.Syntax<SessionUiState, SessionSideEffect>.deliverCompanionText(
        target: String,
        text: String,
        opId: String,
        expectedTarget: String?,
        expectedGeneration: Long?,
    ) {
        val activeEngine = engine() ?: run {
            // The slot is already reserved: settle it honestly as failed.
            failTextDelivery(target, opId, uiText(Res.string.session_session_is_not_connected))
            return
        }
        fun isCurrent() = engine() === activeEngine && state.connection.connectionStatus == ConnectionStatus.CONNECTED
        // In-flight (reserved by the caller) before the send: the correlated
        // host response settles it as Delivered (op-id echo), quiet-sent, or Failed.
        companionRequests.action {
            if (!isCurrent()) {
                // The session changed under the reserved record: settle it
                // instead of leaving a non-trimmable Sending row forever.
                settleReservedText(
                    target,
                    opId,
                    text,
                    SessionTextRoute.COMPANION,
                    SessionTextDeliveryState.Failed(SESSION_CHANGED_BEFORE_SEND_REASON),
                )
                return@action
            }
            val result = activeEngine.invokeDesktopActionCorrelated(
                DesktopCompanionAction("paste_text", text).copy(
                    actionId = opId,
                    expectedTarget = expectedTarget,
                    expectedTargetGeneration = expectedGeneration,
                ),
            )
            if (!isCurrent()) {
                // The result cannot be trusted against a replaced session —
                // and the paste may have applied on the host.
                settleReservedText(
                    target,
                    opId,
                    text,
                    SessionTextRoute.COMPANION,
                    SessionTextDeliveryState.Failed(SESSION_CHANGED_DURING_SEND_REASON),
                )
                return@action
            }
            result
                .onSuccess { correlated ->
                    // Op-id matching: an acknowledgment settles exactly the
                    // record it echoes; a late ack for one submission never
                    // settles another.
                    if (correlated.operationId == null || correlated.operationId == opId) {
                        reduce {
                            state.copy(
                                companion = state.companion.copy(
                                    companionSnapshot = correlated.snapshot.withNotificationContentConsent(
                                        state.companion.notificationContentEnabled,
                                    ),
                                    companionTextSubmissions = acknowledgeTextSubmission(
                                        state.companion.companionTextSubmissions,
                                        target,
                                        opId,
                                    ),
                                ),
                            )
                        }
                    } else {
                        quietTextDelivery(target, opId)
                    }
                }.onFailure { error ->
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    // A stale destination names the current target so the user
                    // can re-target explicitly; a retry stays bound to the
                    // record's captured target and never lands elsewhere silently.
                    failTextDelivery(
                        target,
                        opId,
                        if (error is DesktopCompanionStaleDestinationException) {
                            staleDestinationReason(error.currentTarget)
                        } else {
                            error.message?.let(::verbatim) ?: uiText(Res.string.msg_the_text_could_not_be_delivered)
                        },
                    )
                }
        }
    }

    /**
     * Deliver one reserved literal submission: the fire-and-forget transport
     * has no application-level ack, so a drained batch settles sent-quiet; a
     * dispatch that found no live route — or stopped mid-batch, leaving an
     * UNCERTAIN outcome — settles FAILED, never a quiet success and never an
     * automatic retry.
     */
    private suspend fun org.orbitmvi.orbit.syntax.Syntax<SessionUiState, SessionSideEffect>.deliverLiteralText(
        target: String,
        text: String,
        opId: String,
    ) {
        val events = streamTextSubmission(text)
        if (events.isEmpty()) {
            // Unreachable through the reject-first gate (the literal limit is
            // checked before anything is reserved); settle honestly regardless.
            failTextDelivery(target, opId, literalTextLimitReason(text) ?: uiText(Res.string.msg_the_text_could_not_be_encoded))
            return
        }
        when (val dispatch = dispatchLiteralInput(events)) {
            is LiteralInputDispatch.Sent -> settleReservedText(
                target,
                opId,
                text,
                SessionTextRoute.LITERAL,
                SessionTextDeliveryState.SentUnacknowledged,
            )

            is LiteralInputDispatch.PartialSend -> settleReservedText(
                target,
                opId,
                text,
                SessionTextRoute.LITERAL,
                SessionTextDeliveryState.Failed(
                    uiText(Res.string.msg_text_may_have_partially_applied, dispatch.delivered, events.size, dispatch.reason),
                ),
            )

            is LiteralInputDispatch.Failed -> settleReservedText(
                target,
                opId,
                text,
                SessionTextRoute.LITERAL,
                SessionTextDeliveryState.Failed(dispatch.reason),
            )
        }
    }

    /**
     * Settle one reserved literal record with its honest outcome. If the
     * history was wiped mid-delivery (auto-reconnect resets it while the
     * dispatch was suspended), the cleared draft left this record as the ONLY
     * copy of the text: re-insert it with the outcome instead of losing it.
     */
    private suspend fun org.orbitmvi.orbit.syntax.Syntax<SessionUiState, SessionSideEffect>.settleReservedText(
        target: String,
        opId: String,
        text: String,
        route: SessionTextRoute,
        delivery: SessionTextDeliveryState,
    ) {
        // One pure step against live state: transition the tracked record, or
        // restore it after a history wipe (the cleared draft left this record
        // as the only copy of the text), or respect an explicit user discard.
        reduce {
            state.copy(
                companion = state.companion.copy(
                    companionTextSubmissions = settleReservedTextSubmission(
                        state.companion.companionTextSubmissions,
                        state.companion.dismissedTextOpIds,
                        target,
                        SessionTextSubmission(opId, text, route, delivery),
                        delivery is SessionTextDeliveryState.SentUnacknowledged,
                    ),
                ),
            )
        }
    }

    /** Settle one reserved in-flight record as sent-quiet (no application-level ack exists). */
    private suspend fun org.orbitmvi.orbit.syntax.Syntax<SessionUiState, SessionSideEffect>.quietTextDelivery(
        target: String,
        opId: String,
    ) {
        reduce {
            state.copy(
                companion = state.companion.copy(
                    companionTextSubmissions = markTextSentUnacknowledged(state.companion.companionTextSubmissions, target, opId),
                ),
            )
        }
    }

    /** Settle one reserved record as FAILED with [reason] — the text stays user-owned in the record. */
    private suspend fun org.orbitmvi.orbit.syntax.Syntax<SessionUiState, SessionSideEffect>.failTextDelivery(
        target: String,
        opId: String,
        reason: UiText,
    ) {
        reduce {
            state.copy(
                companion = state.companion.copy(
                    companionTextSubmissions = failTextSubmission(state.companion.companionTextSubmissions, target, opId, reason),
                ),
            )
        }
    }
}
