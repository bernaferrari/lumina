package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.RemoteDisplay
import com.lumina.domain.security.SessionPermissions
import com.lumina.domain.security.allowsInput
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.VideoFrame
import com.lumina.engine.sunshine.InputAdmission
import com.lumina.engine.sunshine.SunshineInputDelivery
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.ui.components.RemoteSpecialKey
import com.lumina.ui.components.RemoteTextDeliveryMode
import com.lumina.ui.components.resolvedKeyCode
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.koin.core.annotation.Factory

/** Keep semantic text input bounded to the host input injector's wire limit. */
internal const val MAX_SESSION_TEXT_BYTES = 16 * 1024

/**
 * Validate the semantic text payload before it reaches a platform transport.
 * This mirrors the host's non-empty, NUL-free, 16 KiB UTF-8 boundary while
 * rejecting unpaired UTF-16 surrogates that cannot be serialized faithfully.
 */
internal fun isValidSessionText(text: String): Boolean {
    if (text.isEmpty()) return false

    var utf8Bytes = 0
    var index = 0
    while (index < text.length) {
        val codeUnit = text[index].code
        when {
            codeUnit == 0 -> return false
            codeUnit in 0xD800..0xDBFF -> {
                if (index + 1 >= text.length) return false
                val low = text[index + 1].code
                if (low !in 0xDC00..0xDFFF) return false
                utf8Bytes += 4
                index += 2
            }
            codeUnit in 0xDC00..0xDFFF -> return false
            codeUnit <= 0x7F -> {
                utf8Bytes += 1
                index++
            }
            codeUnit <= 0x7FF -> {
                utf8Bytes += 2
                index++
            }
            else -> {
                utf8Bytes += 3
                index++
            }
        }
        if (utf8Bytes > MAX_SESSION_TEXT_BYTES) return false
    }
    return utf8Bytes > 0
}

/**
 * Reference frame the video-free input route reports pointer positions in when
 * the session knows nothing more precise: the host's default stream
 * configuration, whose input mapping rescales positions to the real display.
 * Sessions resolve their live geometry via [literalInputReferenceSize] and
 * fall back to this frame only when nothing is known.
 */
internal const val SESSION_INPUT_REFERENCE_WIDTH = 1920
internal const val SESSION_INPUT_REFERENCE_HEIGHT = 1080

/**
 * Maps the remote's Sunshine-shaped literal input onto the engine's wire input
 * events for the video-free route (MSG_INPUT on the session connection). Button
 * indices and key codes already match both wires (0 left, 1 right, 2 middle;
 * Windows virtual-key codes). The host injects absolute positions only, so
 * relative motion is applied to a tracked cursor position.
 *
 * Every absolute move carries the reference frame it was resolved in
 * (`ref_width`/`ref_height` on the wire): the host maps the position FROM
 * that carried frame into the selected display instead of guessing the
 * client's coordinate space from its own stream configuration. Relative
 * motion stays absolute-with-reference on this route — the MSG_INPUT path has
 * no relative form (see [SessionLiteralInputDispatcher]).
 *
 * Pointer and scroll state accumulates in Float and quantizes to the integer
 * wire ONLY on the emitted event: fractional motion keeps its remainder
 * between events, so a +0.25 px move is no longer truncated away each event
 * and a −0.25 px move no longer sheds a whole pixel per event, and fractional
 * scroll deltas emit whole ticks as they accumulate.
 */
internal class SessionLiteralInputMapper(
    private var referenceWidth: Int = SESSION_INPUT_REFERENCE_WIDTH,
    private var referenceHeight: Int = SESSION_INPUT_REFERENCE_HEIGHT,
) {
    private var cursorX = referenceWidth / 2f
    private var cursorY = referenceHeight / 2f

    /** Sub-tick scroll motion carried into the next event. */
    private var scrollRemainderX = 0f
    private var scrollRemainderY = 0f

    /**
     * Re-target the reference frame to the session's live geometry. A real
     * dimension change re-initializes the tracked cursor and scroll remainders
     * (a generation bump: positions from the old frame are meaningless in the
     * new one). Returns true when the geometry changed.
     */
    fun updateReference(width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0 || (width == referenceWidth && height == referenceHeight)) return false
        referenceWidth = width
        referenceHeight = height
        cursorX = width / 2f
        cursorY = height / 2f
        scrollRemainderX = 0f
        scrollRemainderY = 0f
        return true
    }

    fun apply(event: SunshineInputEvent): InputEvent? = when (event) {
        is SunshineInputEvent.MoveAbsolute -> {
            cursorX = (event.x * referenceWidth).coerceIn(0f, (referenceWidth - 1).toFloat())
            cursorY = (event.y * referenceHeight).coerceIn(0f, (referenceHeight - 1).toFloat())
            InputEvent.MouseMove(cursorX.toInt(), cursorY.toInt(), referenceWidth, referenceHeight)
        }
        is SunshineInputEvent.MoveRelative -> {
            cursorX = (cursorX + event.dx).coerceIn(0f, (referenceWidth - 1).toFloat())
            cursorY = (cursorY + event.dy).coerceIn(0f, (referenceHeight - 1).toFloat())
            InputEvent.MouseMove(cursorX.toInt(), cursorY.toInt(), referenceWidth, referenceHeight)
        }
        is SunshineInputEvent.Button -> InputEvent.MouseButton(event.button, event.pressed)
        is SunshineInputEvent.Scroll -> {
            scrollRemainderX += event.dx
            scrollRemainderY += event.dy
            // Whole ticks leave; the fraction stays for the next event.
            val ticksX = scrollRemainderX.toInt()
            val ticksY = scrollRemainderY.toInt()
            scrollRemainderX -= ticksX
            scrollRemainderY -= ticksY
            if (ticksX == 0 && ticksY == 0) null else InputEvent.MouseScroll(ticksX, ticksY)
        }
        is SunshineInputEvent.Key -> InputEvent.Key(event.keyCode, event.pressed)
        is SunshineInputEvent.Text -> InputEvent.Text(event.text)
    }

    fun applyAll(events: List<SunshineInputEvent>): List<InputEvent> = events.mapNotNull(::apply)
}

/** Reference frame dimensions the video-free literal input route maps into. */
internal data class LiteralInputReferenceSize(val width: Int, val height: Int)

/**
 * Resolve the reference frame for the video-free literal input route from what
 * the session actually knows, in precedence order:
 *
 *  1. the companion snapshot's virtual display — the host screen Lumina made
 *     to match this device, exact geometry;
 *  2. the engine-reported displays — the selected display, then the primary,
 *     then the first, each requiring positive dimensions;
 *  3. nothing is known — the documented 1920×1080 default stream frame.
 *
 * Negotiated capability ceilings (`Capability.maxResolution`) are caps, not
 * geometry, so they never place the pointer.
 */
internal fun literalInputReferenceSize(
    companionSnapshot: DesktopCompanionSnapshot?,
    displays: List<RemoteDisplay>,
    selectedDisplayIndex: Int,
): LiteralInputReferenceSize {
    companionSnapshot?.virtualDisplay
        ?.takeIf { it.width > 0 && it.height > 0 }
        ?.let { return LiteralInputReferenceSize(it.width, it.height) }
    val display = displays.firstOrNull { it.index == selectedDisplayIndex && it.width > 0 && it.height > 0 }
        ?: displays.firstOrNull { it.primary && it.width > 0 && it.height > 0 }
        ?: displays.firstOrNull { it.width > 0 && it.height > 0 }
    return display?.let { LiteralInputReferenceSize(it.width, it.height) }
        ?: LiteralInputReferenceSize(SESSION_INPUT_REFERENCE_WIDTH, SESSION_INPUT_REFERENCE_HEIGHT)
}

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
    data class PartialSend(val route: LiteralInputRoute, val delivered: Int, val reason: String) : LiteralInputDispatch

    /** Nothing was sent; [reason] explains the route loss or transport error. */
    data class Failed(val reason: String) : LiteralInputDispatch
}

/** Route-loss reason shared by every literal dispatch caller. */
internal const val NO_LITERAL_INPUT_ROUTE_REASON = "The session connection is unavailable."

/** Permission-gate refusal reason: the viewer lost input rights while the batch was queued behind another. */
internal const val NO_LITERAL_INPUT_PERMISSION_REASON = "Input is not allowed in this session right now."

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
) {
    private val mapper = SessionLiteralInputMapper()
    private val ledger = HeldKeyLedger()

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
    ): LiteralInputDispatch = transaction.withLock { dispatchLocked(events, referenceSize) }

    private suspend fun dispatchLocked(events: List<SunshineInputEvent>, referenceSize: LiteralInputReferenceSize): LiteralInputDispatch {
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
        val admitted = plan.admittedIndices.map { events[it] }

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
                            LiteralInputDispatch.Failed(delivery.reason)
                        } else {
                            LiteralInputDispatch.PartialSend(LiteralInputRoute.SUNSHINE_STREAM, delivery.delivered, delivery.reason)
                        }
                    }

                    is SunshineInputDelivery.NotAdmitted -> LiteralInputDispatch.Failed(
                        when (val admission = delivery.admission) {
                            is InputAdmission.Accepted -> "The input was admitted but never delivered."
                            is InputAdmission.Rejected -> admission.reason
                            is InputAdmission.SessionFailed -> admission.reason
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
                        val result = sessionEngine.sendInputEvent(mapped)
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
                        LiteralInputDispatch.Failed(error.message ?: "The input could not be delivered.")
                    } else {
                        LiteralInputDispatch.PartialSend(
                            LiteralInputRoute.SESSION_CONNECTION,
                            deliveredOriginal,
                            error.message ?: "The input could not be delivered.",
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
                        "releases abandoned to the route's own teardown",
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

/**
 * Session input dispatch helpers (engine sends only; VM owns Orbit). Each helper
 * consults the viewer-side [SessionPermissions] profile via [allowsInput] before
 * dispatching, so a watch-only / input-restricted viewer never emits input.
 */
@Factory
class SessionInputActions {
    val keyRepeat = SessionKeyRepeat()
    val modifiers = SessionModifierTracker()
    private val clockOrigin = kotlin.time.TimeSource.Monotonic.markNow()

    fun nowMs(): Long = clockOrigin.elapsedNow().inWholeMilliseconds

    suspend fun sendKeyTap(engine: ProtocolEngine?, keyCode: Int, permissions: SessionPermissions) {
        if (keyCode == 0 || !permissions.allowsInput()) return
        val mods = modifiers.modifiers
        engine?.sendInputEvent(InputEvent.Key(keyCode = keyCode, pressed = true, modifiers = mods))
        engine?.sendInputEvent(InputEvent.Key(keyCode = keyCode, pressed = false, modifiers = mods))
    }

    suspend fun sendKeyDown(engine: ProtocolEngine?, keyCode: Int, nowMs: Long, permissions: SessionPermissions) {
        if (keyCode == 0 || !permissions.allowsInput()) return
        modifiers.onKey(keyCode, pressed = true)
        if (!keyRepeat.onPress(keyCode, modifiers.modifiers, nowMs)) return
        engine?.sendInputEvent(InputEvent.Key(keyCode = keyCode, pressed = true, modifiers = modifiers.modifiers))
    }

    suspend fun sendKeyUp(engine: ProtocolEngine?, keyCode: Int, permissions: SessionPermissions) {
        if (keyCode == 0 || !permissions.allowsInput()) return
        keyRepeat.onRelease(keyCode)
        modifiers.onKey(keyCode, pressed = false)
        engine?.sendInputEvent(InputEvent.Key(keyCode = keyCode, pressed = false, modifiers = modifiers.modifiers))
    }

    suspend fun pollKeyRepeat(engine: ProtocolEngine?, nowMs: Long, permissions: SessionPermissions) {
        if (!permissions.allowsInput()) return
        keyRepeat.poll(nowMs).forEach { held ->
            engine?.sendInputEvent(
                InputEvent.Key(keyCode = held.keyCode, pressed = true, modifiers = held.modifiers),
            )
        }
    }

    suspend fun flushModifiers(engine: ProtocolEngine?, permissions: SessionPermissions) {
        val releasedModifiers = modifiers.reset()
        val releasedKeys = keyRepeat.reset()
        if (!permissions.allowsInput()) return
        val alreadyReleased = releasedModifiers.toHashSet()
        releasedModifiers.forEach { keyCode ->
            engine?.sendInputEvent(InputEvent.Key(keyCode = keyCode, pressed = false, modifiers = 0))
        }
        releasedKeys.forEach { held ->
            if (held.keyCode !in alreadyReleased) {
                engine?.sendInputEvent(
                    InputEvent.Key(keyCode = held.keyCode, pressed = false, modifiers = 0),
                )
            }
        }
    }

    suspend fun sendImeCommit(engine: ProtocolEngine?, text: String, permissions: SessionPermissions): Result<Unit>? {
        if (!isValidSessionText(text) || !permissions.allowsInput()) return null
        return engine?.sendTextInput(text)
    }

    suspend fun sendSpecialKey(engine: ProtocolEngine?, key: RemoteSpecialKey, isVncSession: Boolean, permissions: SessionPermissions) {
        sendKeyTap(engine, key.resolvedKeyCode(isVncSession), permissions)
    }

    suspend fun sendKeyCode(engine: ProtocolEngine?, keyCode: Int, isVncSession: Boolean, permissions: SessionPermissions) {
        val code = RemoteSpecialKey(label = "", keyCode = keyCode).resolvedKeyCode(isVncSession)
        sendKeyTap(engine, code, permissions)
    }

    suspend fun sendEvent(engine: ProtocolEngine?, event: InputEvent, permissions: SessionPermissions) {
        if (!permissions.allowsInput() || !event.isValidTextInput()) return
        engine?.sendInputEvent(event)
    }

    suspend fun sendAbsoluteTap(
        engine: ProtocolEngine?,
        frame: VideoFrame,
        normalizedX: Float,
        normalizedY: Float,
        permissions: SessionPermissions,
    ) {
        if (!permissions.allowsInput()) return
        val point = SessionInputMath.normalizedToFrame(normalizedX, normalizedY, frame.width, frame.height) ?: return
        engine?.sendInputEvent(InputEvent.MouseMove(point.x, point.y, frame.width, frame.height))
        engine?.sendInputEvent(InputEvent.MouseButton(button = 0, pressed = true))
        engine?.sendInputEvent(InputEvent.MouseButton(button = 0, pressed = false))
    }

    suspend fun sendTrackpadTap(
        engine: ProtocolEngine?,
        frame: VideoFrame,
        cursorX: Float,
        cursorY: Float,
        permissions: SessionPermissions,
    ) {
        sendAbsoluteTap(engine, frame, cursorX, cursorY, permissions)
    }

    suspend fun sendAbsoluteMove(
        engine: ProtocolEngine?,
        frame: VideoFrame,
        normalizedX: Float,
        normalizedY: Float,
        permissions: SessionPermissions,
    ) {
        if (!permissions.allowsInput()) return
        val point = SessionInputMath.normalizedToFrame(normalizedX, normalizedY, frame.width, frame.height) ?: return
        engine?.sendInputEvent(InputEvent.MouseMove(point.x, point.y, frame.width, frame.height))
    }

    suspend fun sendAbsoluteDragStart(
        engine: ProtocolEngine?,
        frame: VideoFrame,
        normalizedX: Float,
        normalizedY: Float,
        permissions: SessionPermissions,
    ) {
        if (!permissions.allowsInput()) return
        val point = SessionInputMath.normalizedToFrame(normalizedX, normalizedY, frame.width, frame.height) ?: return
        engine?.sendInputEvent(InputEvent.MouseMove(point.x, point.y, frame.width, frame.height))
        engine?.sendInputEvent(InputEvent.MouseButton(button = 0, pressed = true))
    }

    suspend fun sendAbsoluteDragEnd(engine: ProtocolEngine?, permissions: SessionPermissions) {
        if (!permissions.allowsInput()) return
        engine?.sendInputEvent(InputEvent.MouseButton(button = 0, pressed = false))
    }

    suspend fun sendRightClick(
        engine: ProtocolEngine?,
        frame: VideoFrame,
        normalizedX: Float,
        normalizedY: Float,
        permissions: SessionPermissions,
    ) {
        if (!permissions.allowsInput()) return
        val point = SessionInputMath.normalizedToFrame(normalizedX, normalizedY, frame.width, frame.height) ?: return
        engine?.sendInputEvent(InputEvent.MouseMove(point.x, point.y, frame.width, frame.height))
        engine?.sendInputEvent(InputEvent.MouseButton(button = 1, pressed = true))
        engine?.sendInputEvent(InputEvent.MouseButton(button = 1, pressed = false))
    }

    suspend fun sendScroll(engine: ProtocolEngine?, deltaX: Int, deltaY: Int, permissions: SessionPermissions) {
        if (!permissions.allowsInput()) return
        if (deltaX == 0 && deltaY == 0) return
        engine?.sendInputEvent(InputEvent.MouseScroll(deltaX, deltaY))
    }

    suspend fun sendText(
        engine: ProtocolEngine?,
        text: String,
        mode: RemoteTextDeliveryMode,
        permissions: SessionPermissions,
    ): Result<Unit>? {
        if (!isValidSessionText(text) || !permissions.allowsInput()) return null
        return when (mode) {
            RemoteTextDeliveryMode.PASTE -> engine?.sendPasteText(text)
            RemoteTextDeliveryMode.TYPE -> sendImeCommit(engine, text, permissions)
        }
    }

    fun trackpadDragResult(
        cursorX: Float,
        cursorY: Float,
        deltaX: Float,
        deltaY: Float,
        canvasWidth: Float,
        canvasHeight: Float,
        frame: VideoFrame,
    ) = SessionInputMath.trackpadDrag(
        cursorX = cursorX,
        cursorY = cursorY,
        deltaX = deltaX,
        deltaY = deltaY,
        canvasWidth = canvasWidth,
        canvasHeight = canvasHeight,
        frameWidth = frame.width,
        frameHeight = frame.height,
    )
}

private fun InputEvent.isValidTextInput(): Boolean = when (this) {
    is InputEvent.Text -> isValidSessionText(text)
    is InputEvent.PasteText -> isValidSessionText(text)
    else -> true
}
