package com.lumina.ui.viewmodel.session

import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.sunshine.InputAdmission
import com.lumina.engine.sunshine.SunshineInputDelivery
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_input_is_not_allowed_right_now
import com.lumina.ui.res.msg_the_input_could_not_be_delivered
import com.lumina.ui.res.msg_the_input_was_admitted_but_never
import com.lumina.ui.res.msg_the_session_connection_is_unavailable
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The transport one dispatched literal-input batch travelled. */
internal enum class LiteralInputRoute {
    /** Sunshine's own connection while its stream is live. */
    SUNSHINE_STREAM,

    /** The session's authenticated connection (MSG_INPUT) with the video stopped. */
    SESSION_CONNECTION,
}

/**
 * The Sunshine literal route's live backend instance, read once per batch:
 * the streaming session's generation plus the controller ref wired to it.
 * Null when the stream is not streaming.
 */
internal data class SunshineLiteralRoute(
    val sessionGeneration: Long,
    /** The controller instance bound to this route — compared by reference for backend-instance identity. */
    val sender: Any?,
)

/**
 * Explicit outcome of one literal-input batch. Null is never used to report a
 * dispatch: a lost route is [Failed], never a silent success.
 */
internal sealed interface LiteralInputDispatch {
    /** The whole batch was handed to one live transport. */
    data class Sent(val route: LiteralInputRoute) : LiteralInputDispatch

    /**
     * UNCERTAIN outcome: only [delivered] events of the batch (in batch
     * order) provably reached the backend before [reason] stopped the drain.
     * The UI must never auto-retry through the alternative route — part of
     * the batch may already be applied, so a retry could duplicate it. Print
     * the ambiguity and leave the retry decision explicit.
     */
    data class PartialSend(val route: LiteralInputRoute, val delivered: Int, val reason: UiText) : LiteralInputDispatch

    /** Nothing was sent; [reason] explains the route loss or transport error. */
    data class Failed(val reason: UiText) : LiteralInputDispatch
}

/** Route-loss reason shared by every literal dispatch caller. */
internal val NO_LITERAL_INPUT_ROUTE_REASON: UiText = uiText(Res.string.msg_the_session_connection_is_unavailable)

/** Permission-gate refusal reason: the viewer lost input rights while the batch was queued behind another. */
internal val NO_LITERAL_INPUT_PERMISSION_REASON: UiText = uiText(Res.string.msg_input_is_not_allowed_right_now)

/**
 * The session-owned literal input dispatcher: ONE entry for every literal
 * sender — hardware keys, gestures, chords, key accessories, text submissions.
 * The route is chosen ONCE PER BATCH from live state: a live Sunshine stream
 * carries the batch on its own connection, otherwise the WHOLE batch is mapped
 * through [SessionLiteralInputMapper] onto the session engine's MSG_INPUT
 * route, and with neither route alive the dispatch fails explicitly. A batch
 * is never split across transports.
 *
 * Truthful receipts. The Sunshine route returns [LiteralInputDispatch.Sent]
 * ONLY when the session admitted AND drained the batch
 * ([SunshineInputDelivery.Delivered]); a refusal — stream stopped/replaced
 * between selection and admission, saturated queue (SessionFailed) — is
 * [LiteralInputDispatch.Failed], never a quiet success. A batch that stopped
 * mid-drain is [LiteralInputDispatch.PartialSend]: UNCERTAIN, and the caller
 * must not auto-retry it through the alternative route.
 *
 * Held keys/buttons are owned PER BACKEND INSTANCE by [HeldKeyLedger], keyed
 * by [InputRouteIdentity] (route kind, session generation, sender ref) —
 * replacing one native session with another native session is a different
 * identity. When the chosen identity differs from the previous batch's — or
 * no route is alive at all — the previous identities' held state is released
 * FIRST with synthesized release events dispatched to THE ORIGINAL
 * IDENTITY'S sender, pinned to its session generation so a replacement
 * session can never receive an unpaired release. The ledger follows
 * acceptance: hold decisions are planned before the send and committed only
 * from delivery truth, so a rejected batch leaves the ledger untouched and a
 * partially delivered release keeps its key marked unresolved for a later
 * bounded-retry cleanup (cleanup retries releases only — never a user-action
 * replay). A handoff that could not deliver its releases is reported
 * UNCONFIRMED through [heldStateHandoff] for diagnostics — it is never
 * claimed as a confirmed handoff. Later release events for handoff-released
 * keys are swallowed (their release already happened on the press identity),
 * so no sink ever observes an unpaired release.
 *
 * EXCLUSIVE INPUT TRANSACTION. The ENTIRE mutable input transaction — route
 * selection, the old-route cleanup sweep, ledger planning, the delivery
 * await, and the ledger commit — runs under one session-owned [Mutex]
 * ([transaction]) held across [dispatch]'s body, so every entry (raw events,
 * chords, gestures, accessories, text submissions — anything that reaches
 * [dispatch]) serializes: no two batches can interleave plan/deliver/commit
 * and leave the ledger holding a stale entry for a key whose release already
 * traveled. Availability is RE-CHECKED AFTER the boundary is acquired —
 * permission via [inputPermitted] and routes via [sunshineRoute]/
 * [activeEngine] — because state may have changed while a batch was queued
 * behind an earlier one.
 *
 * Cancellation and teardown never wait on this boundary: a dispatch owner
 * suspended mid-delivery observes cancellation promptly ([Mutex.withLock]
 * releases in its `finally`, and the queued lock attempt is cancellable),
 * while teardown/revocation/close paths run COMPLETELY OUTSIDE the boundary —
 * they never acquire [transaction], so emergency closure cannot block behind
 * a stalled delivery; the cancelled batch simply never commits and the
 * affected backend's own teardown raises whatever it still holds.
 */
internal class SessionLiteralInputDispatcher(
    private val sunshineRoute: () -> SunshineLiteralRoute?,
    private val deliverOverSunshineStream: suspend (events: List<SunshineInputEvent>, sessionGeneration: Long) -> SunshineInputDelivery,
    private val activeEngine: () -> ProtocolEngine?,
    private val inputPermitted: () -> Boolean = { true },
    private val heldStateHandoff: (HeldStateHandoff) -> Unit = {},
    private val reverseScroll: () -> Boolean = { false },
) {
    private val mapper = SessionLiteralInputMapper()
    private val ledger = HeldKeyLedger()

    /** See [SessionLiteralInputMapper.followRealPointer]. */
    fun followRealPointer(normX: Float, normY: Float) =
        mapper.followRealPointer(normX, normY, kotlin.time.Clock.System.now().toEpochMilliseconds())

    /** The exclusive input transaction: one dispatch's whole body at a time. */
    private val transaction = Mutex()

    private var generationCounter = 0L

    /**
     * Dispatch one batch atomically UNDER THE EXCLUSIVE INPUT TRANSACTION
     * ([transaction]): route selection, the cleanup sweep, planning, the
     * delivery await and the commit happen as one serialized unit, so
     * concurrent callers queue instead of interleaving. Permission and route
     * availability are re-checked AFTER the boundary is acquired — state may
     * have changed while this batch was queued behind an earlier one.
     * [referenceSize] re-targets the mapper's frame when the session geometry
     * changed since the last batch (the tracked cursor re-initializes).
     */
    suspend fun dispatch(
        events: List<SunshineInputEvent>,
        referenceSize: LiteralInputReferenceSize = LiteralInputReferenceSize(
            SESSION_INPUT_REFERENCE_WIDTH,
            SESSION_INPUT_REFERENCE_HEIGHT,
        ),
        presentedFrameUs: Long? = activeEngine()?.presentedFrameTimestampUs,
    ): LiteralInputDispatch = transaction.withLock { dispatchLocked(events, referenceSize, presentedFrameUs) }

    /** Cleanup is limited to input actually admitted on its original route; it never grants new input. */
    suspend fun releaseHeld() = transaction.withLock {
        ledger.pendingCleanupIdentities(exclude = null).forEach { cleanupIdentity(it) }
    }

    private suspend fun dispatchLocked(
        events: List<SunshineInputEvent>,
        referenceSize: LiteralInputReferenceSize,
        presentedFrameUs: Long?,
    ): LiteralInputDispatch {
        // Re-checked after acquiring the boundary: the viewer may have lost
        // input permission (or the connection) while queued behind a stalled
        // earlier batch. Nothing travels and nothing is planned.
        if (!inputPermitted()) return LiteralInputDispatch.Failed(NO_LITERAL_INPUT_PERMISSION_REASON)

        val generation = ++generationCounter
        val engine = activeEngine()
        val sunshine = sunshineRoute()
        val identity = when {
            sunshine != null -> InputRouteIdentity(LiteralInputRoute.SUNSHINE_STREAM, sunshine.sessionGeneration, sunshine.sender)
            engine != null -> InputRouteIdentity(LiteralInputRoute.SESSION_CONNECTION, 0L, engine)
            else -> null
        }

        // Route/identity change (or an older identity with unresolved
        // releases): release everything those identities still hold, targeted
        // at THEIR senders, BEFORE this batch rides the new identity.
        ledger.pendingCleanupIdentities(exclude = identity).forEach { cleanupIdentity(it) }

        if (identity == null) return LiteralInputDispatch.Failed(NO_LITERAL_INPUT_ROUTE_REASON)

        // Hold decisions are planned, not applied: the ledger only changes
        // once the transport reports what actually happened.
        val plan = ledger.plan(identity, events, generation)
        // Native hosts own their direction setting. Sunshine and adapters without that
        // capability invert here, once, for hardware and touch input alike.
        val invertHere = reverseScroll() &&
            (identity.routeKind == LiteralInputRoute.SUNSHINE_STREAM || engine?.scrollDirectionHandledByHost != true)
        val admitted = plan.admittedIndices.map { index ->
            when (val event = events[index]) {
                is SunshineInputEvent.Scroll -> if (invertHere) event.copy(dy = -event.dy) else event
                else -> event
            }
        }

        return when (identity.routeKind) {
            LiteralInputRoute.SUNSHINE_STREAM -> {
                if (admitted.isEmpty()) {
                    ledger.commit(plan)
                    return LiteralInputDispatch.Sent(LiteralInputRoute.SUNSHINE_STREAM)
                }
                // Pinned to the selected identity's generation: a session
                // replaced between selection and admission refuses the batch
                // instead of quietly re-routing it to the new backend.
                when (val delivery = deliverOverSunshineStream(admitted, identity.sessionGeneration)) {
                    is SunshineInputDelivery.Delivered -> {
                        ledger.commit(plan)
                        LiteralInputDispatch.Sent(LiteralInputRoute.SUNSHINE_STREAM)
                    }

                    is SunshineInputDelivery.PartiallyDelivered -> {
                        ledger.commit(plan, deliveredOriginalCount(plan, delivery.delivered))
                        if (delivery.delivered == 0) {
                            LiteralInputDispatch.Failed(verbatim(delivery.reason))
                        } else {
                            LiteralInputDispatch.PartialSend(
                                LiteralInputRoute.SUNSHINE_STREAM,
                                delivery.delivered,
                                verbatim(delivery.reason),
                            )
                        }
                    }

                    is SunshineInputDelivery.NotAdmitted -> LiteralInputDispatch.Failed(
                        when (val admission = delivery.admission) {
                            is InputAdmission.Accepted -> uiText(Res.string.msg_the_input_was_admitted_but_never)
                            is InputAdmission.Rejected -> verbatim(admission.reason)
                            is InputAdmission.SessionFailed -> verbatim(admission.reason)
                        },
                    )
                }
            }

            LiteralInputRoute.SESSION_CONNECTION -> {
                val sessionEngine = identity.sender as? ProtocolEngine
                    ?: return LiteralInputDispatch.Failed(NO_LITERAL_INPUT_ROUTE_REASON)
                mapper.updateReference(referenceSize.width, referenceSize.height)
                var failure: Throwable? = null
                var deliveredOriginal = 0
                for (event in admitted) {
                    val mapped = mapper.apply(event)
                    if (mapped != null) {
                        val result = sessionEngine.sendInputEventForFrame(mapped, presentedFrameUs)
                        if (result.isFailure) {
                            failure = result.exceptionOrNull()
                            break
                        }
                    }
                    deliveredOriginal++
                }
                ledger.commit(plan, deliveredOriginalCount(plan, deliveredOriginal))
                failure?.let { error ->
                    if (deliveredOriginal == 0) {
                        LiteralInputDispatch.Failed(
                            error.message?.let(::verbatim) ?: uiText(Res.string.msg_the_input_could_not_be_delivered),
                        )
                    } else {
                        LiteralInputDispatch.PartialSend(
                            LiteralInputRoute.SESSION_CONNECTION,
                            deliveredOriginal,
                            error.message?.let(::verbatim) ?: uiText(Res.string.msg_the_input_could_not_be_delivered),
                        )
                    }
                } ?: LiteralInputDispatch.Sent(LiteralInputRoute.SESSION_CONNECTION)
            }
        }
    }

    /**
     * Translate a delivered count over the ADMITTED sub-batch back into a
     * count over the ORIGINAL batch order: everything up to and including
     * the last delivered admitted event is settled (swallowed events in
     * between never travel).
     */
    private fun deliveredOriginalCount(plan: HeldKeyLedger.LedgerPlan, deliveredAdmitted: Int): Int {
        val admitted = plan.admittedIndices
        if (deliveredAdmitted <= 0) return 0
        val bounded = minOf(deliveredAdmitted, admitted.size)
        return admitted[bounded - 1] + 1
    }

    /**
     * Release one identity's held keys/buttons, targeted at the identity
     * that PRESSED them. Sunshine cleanup is pinned to the press generation
     * (a replacement session refuses it; its teardown owns the release) and
     * engine cleanup goes to the press-time engine instance. Partial
     * cleanups keep their undelivered releases in the ledger for a bounded
     * retry on a later route change; a confirmed cleanup or a refused
     * (dead/replaced) identity resolves the entries — its own teardown
     * raises the held input.
     */
    private suspend fun cleanupIdentity(previous: InputRouteIdentity) {
        val held = ledger.heldForHandoff(previous)
        if (held.isEmpty()) return
        val events = held.map { it.event }
        when (previous.routeKind) {
            LiteralInputRoute.SUNSHINE_STREAM -> {
                when (val delivery = deliverOverSunshineStream(events, previous.sessionGeneration)) {
                    is SunshineInputDelivery.Delivered -> {
                        ledger.markHandoffReleased(previous)
                        heldStateHandoff(
                            HeldStateHandoff(
                                route = previous.routeKind,
                                releases = events,
                                generations = held.map { it.generation },
                                confirmed = true,
                                reason = null,
                            ),
                        )
                    }

                    is SunshineInputDelivery.NotAdmitted -> {
                        ledger.markHandoffReleased(previous)
                        heldStateHandoff(
                            HeldStateHandoff(
                                route = previous.routeKind,
                                releases = events,
                                generations = held.map { it.generation },
                                confirmed = false,
                                reason = when (val admission = delivery.admission) {
                                    is InputAdmission.SessionFailed ->
                                        "sunshine session failed (${admission.reason}); held input left to session teardown"

                                    else ->
                                        "sunshine stream stopped or replaced; held input released by stream teardown (connection close)"
                                },
                            ),
                        )
                    }

                    is SunshineInputDelivery.PartiallyDelivered -> resolvePartialCleanup(previous, held, delivery.delivered) {
                        "held-input cleanup only partially delivered (${delivery.delivered} of ${events.size}); " +
                            "kept in the ledger for bounded retry"
                    }
                }
            }

            LiteralInputRoute.SESSION_CONNECTION -> {
                val engine = previous.sender as? ProtocolEngine
                if (engine == null) {
                    ledger.markHandoffReleased(previous)
                    heldStateHandoff(
                        HeldStateHandoff(
                            route = previous.routeKind,
                            releases = events,
                            generations = held.map { it.generation },
                            confirmed = false,
                            reason = "session connection unavailable; held input left to the host input-owner teardown",
                        ),
                    )
                    return
                }
                var failure: Throwable? = null
                var delivered = 0
                for (release in events) {
                    mapper.apply(release)?.let { mapped ->
                        val result = engine.sendInputEvent(mapped)
                        if (result.isFailure) {
                            if (failure == null) failure = result.exceptionOrNull()
                            break
                        }
                    }
                    delivered++
                }
                val error = failure
                if (error == null) {
                    ledger.markHandoffReleased(previous)
                    heldStateHandoff(
                        HeldStateHandoff(
                            route = previous.routeKind,
                            releases = events,
                            generations = held.map { it.generation },
                            confirmed = true,
                            reason = null,
                        ),
                    )
                } else {
                    resolvePartialCleanup(previous, held, delivered) {
                        "held-input cleanup only partially delivered ($delivered of ${events.size}: ${error.message}); " +
                            "kept in the ledger for bounded retry"
                    }
                }
            }
        }
    }

    /** Common resolution for a cleanup that stopped mid-delivery: bounded retries, never a user-action replay. */
    private suspend fun resolvePartialCleanup(
        previous: InputRouteIdentity,
        held: List<HeldKeyLedger.HeldRelease>,
        delivered: Int,
        reason: () -> String,
    ) {
        val events = held.map { it.event }
        val attempts = ledger.markCleanupPartial(previous, delivered)
        if (attempts >= MAX_RELEASE_CLEANUP_ATTEMPTS) {
            ledger.markHandoffReleased(previous)
            heldStateHandoff(
                HeldStateHandoff(
                    route = previous.routeKind,
                    releases = events,
                    generations = held.map { it.generation },
                    confirmed = false,
                    reason = "held-input cleanup retried $attempts times without confirmation; " +
                        "releases abandoned to the route’s own teardown",
                ),
            )
        } else {
            heldStateHandoff(
                HeldStateHandoff(
                    route = previous.routeKind,
                    releases = events,
                    generations = held.map { it.generation },
                    confirmed = false,
                    reason = reason(),
                ),
            )
        }
    }
}

/** Diagnostic report for one held-state handoff between literal input routes. */
internal data class HeldStateHandoff(
    /** The route whose held keys/buttons were released. */
    val route: LiteralInputRoute,
    /** The synthesized release events dispatched to that route. */
    val releases: List<SunshineInputEvent>,
    /** The dispatch generations the released items were pressed under. */
    val generations: List<Long>,
    /** False when the old route was unreachable and its teardown owns the release. */
    val confirmed: Boolean,
    /** Why the handoff is unconfirmed; null on a confirmed handoff. */
    val reason: String? = null,
)
