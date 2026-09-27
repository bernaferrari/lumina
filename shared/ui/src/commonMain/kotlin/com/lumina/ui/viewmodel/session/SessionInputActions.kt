package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.RemoteDisplay
import com.lumina.domain.security.SessionPermissions
import com.lumina.domain.security.allowsInput
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.VideoFrame
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.engine.sunshine.SunshineStreamPhase
import com.lumina.ui.components.RemoteSpecialKey
import com.lumina.ui.components.RemoteTextDeliveryMode
import com.lumina.ui.components.resolvedKeyCode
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
 * Explicit outcome of one literal-input batch. Null is never used to report a
 * dispatch: a lost route is [Failed], never a silent success.
 */
internal sealed interface LiteralInputDispatch {
    /** The whole batch was handed to one live transport. */
    data class Sent(val route: LiteralInputRoute) : LiteralInputDispatch

    /** Nothing was sent; [reason] explains the route loss or transport error. */
    data class Failed(val reason: String) : LiteralInputDispatch
}

/** Route-loss reason shared by every literal dispatch caller. */
internal const val NO_LITERAL_INPUT_ROUTE_REASON = "The session connection is unavailable."

/**
 * The session-owned literal input dispatcher: ONE entry for every literal
 * sender — hardware keys, gestures, chords, key accessories, text submissions.
 * The route is chosen ONCE PER BATCH from live state: a live Sunshine stream
 * carries the batch on its own connection, otherwise the WHOLE batch is mapped
 * through [SessionLiteralInputMapper] onto the session engine's MSG_INPUT
 * route, and with neither route alive the dispatch fails explicitly. A batch
 * is never split across transports.
 *
 * Held keys/buttons are owned PER ROUTE by [HeldKeyLedger]. When the chosen
 * route differs from the previous batch's route — or no route is alive at all
 * — the previous route's held state is released FIRST with synthesized
 * release events dispatched to THAT route (best effort: a Sunshine stream that
 * already left STREAMING drops them, and its stop/teardown closes the
 * connection, on which the Sunshine host raises every held key/button; an
 * engine whose session connection is gone leaves the release to the host's
 * input-owner teardown, which also raises held input). A handoff that could
 * not deliver its releases is reported UNCONFIRMED through [heldStateHandoff]
 * for diagnostics — it is never claimed as a confirmed handoff. Later release
 * events for handoff-released keys are swallowed (their release already
 * happened on the press route), so no sink ever observes an unpaired release.
 */
internal class SessionLiteralInputDispatcher(
    private val sunshinePhase: () -> SunshineStreamPhase,
    private val sendOverSunshineStream: (List<SunshineInputEvent>) -> Unit,
    private val activeEngine: () -> ProtocolEngine?,
    private val heldStateHandoff: (HeldStateHandoff) -> Unit = {},
) {
    private val mapper = SessionLiteralInputMapper()
    private val ledger = HeldKeyLedger()
    private var lastRoute: LiteralInputRoute? = null
    private var generationCounter = 0L

    /**
     * Dispatch one batch atomically: the route is read from live state once,
     * up front, and every event of the batch follows that single decision.
     * [referenceSize] re-targets the mapper's frame when the session geometry
     * changed since the last batch (the tracked cursor re-initializes).
     */
    suspend fun dispatch(
        events: List<SunshineInputEvent>,
        referenceSize: LiteralInputReferenceSize = LiteralInputReferenceSize(
            SESSION_INPUT_REFERENCE_WIDTH,
            SESSION_INPUT_REFERENCE_HEIGHT,
        ),
    ): LiteralInputDispatch {
        val generation = ++generationCounter
        val route = currentRoute()
        if (route != lastRoute) releasePreviousRouteHeldState()
        lastRoute = route

        // The ledger pairs every press with its release on the press route:
        // releases whose press a route handoff already released are swallowed
        // here so the wire never carries an unpaired release. A batch with no
        // route records nothing — it never reaches a sink.
        val admitted =
            if (route == null) {
                emptyList()
            } else {
                events.filter { event ->
                    ledger.apply(route, event, generation) !is HoldDecision.Swallow
                }
            }

        return when (route) {
            LiteralInputRoute.SUNSHINE_STREAM -> {
                if (admitted.isNotEmpty()) sendOverSunshineStream(admitted)
                LiteralInputDispatch.Sent(LiteralInputRoute.SUNSHINE_STREAM)
            }

            LiteralInputRoute.SESSION_CONNECTION -> {
                val engine = activeEngine() ?: return LiteralInputDispatch.Failed(NO_LITERAL_INPUT_ROUTE_REASON)
                mapper.updateReference(referenceSize.width, referenceSize.height)
                var failure: Throwable? = null
                mapper.applyAll(admitted).forEach { event ->
                    engine.sendInputEvent(event).onFailure { error -> if (failure == null) failure = error }
                }
                failure?.let { error ->
                    LiteralInputDispatch.Failed(error.message ?: "The input could not be delivered.")
                } ?: LiteralInputDispatch.Sent(LiteralInputRoute.SESSION_CONNECTION)
            }

            null -> LiteralInputDispatch.Failed(NO_LITERAL_INPUT_ROUTE_REASON)
        }
    }

    private fun currentRoute(): LiteralInputRoute? = when {
        sunshinePhase() == SunshineStreamPhase.STREAMING -> LiteralInputRoute.SUNSHINE_STREAM
        activeEngine() != null -> LiteralInputRoute.SESSION_CONNECTION
        else -> null
    }

    /**
     * Release the previous route's held keys/buttons before anything rides the
     * new route. Releases are synthesized to the OLD route; when that route is
     * dead the release relies on its teardown (documented per route above) and
     * the handoff is reported unconfirmed.
     */
    private suspend fun releasePreviousRouteHeldState() {
        val previous = lastRoute ?: return
        val held = ledger.heldForHandoff(previous)
        ledger.markHandoffReleased(previous)
        if (held.isEmpty()) return
        val events = held.map { it.event }
        when (previous) {
            LiteralInputRoute.SUNSHINE_STREAM -> {
                // Best effort: SunshineSession drops sends once the phase left
                // STREAMING, and its teardown closes the connection — the
                // Sunshine host raises all held input on disconnect.
                sendOverSunshineStream(events)
                val confirmed = sunshinePhase() == SunshineStreamPhase.STREAMING
                heldStateHandoff(
                    HeldStateHandoff(
                        route = previous,
                        releases = events,
                        generations = held.map { it.generation },
                        confirmed = confirmed,
                        reason = if (confirmed) {
                            null
                        } else {
                            "sunshine stream stopped; held input released by stream teardown (connection close)"
                        },
                    ),
                )
            }

            LiteralInputRoute.SESSION_CONNECTION -> {
                val engine = activeEngine()
                if (engine == null) {
                    heldStateHandoff(
                        HeldStateHandoff(
                            route = previous,
                            releases = events,
                            generations = held.map { it.generation },
                            confirmed = false,
                            reason = "session connection unavailable; held input left to the host input-owner teardown",
                        ),
                    )
                } else {
                    var failure: Throwable? = null
                    mapper.applyAll(events).forEach { event ->
                        engine.sendInputEvent(event).onFailure { error -> if (failure == null) failure = error }
                    }
                    heldStateHandoff(
                        HeldStateHandoff(
                            route = previous,
                            releases = events,
                            generations = held.map { it.generation },
                            confirmed = failure == null,
                            reason = failure?.message,
                        ),
                    )
                }
            }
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
