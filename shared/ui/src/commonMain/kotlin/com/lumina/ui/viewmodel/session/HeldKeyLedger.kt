package com.lumina.ui.viewmodel.session

import com.lumina.engine.sunshine.SunshineInputEvent

/**
 * The ledger's verdict for one literal input event.
 */
internal sealed interface HoldDecision {
    /** The event travels its batch's route. */
    object Forward : HoldDecision

    /**
     * The event is dropped: its press was already released by a route handoff
     * ([route] pressed it, [generation] is the batch that did), so forwarding
     * the release to the current route would hand that sink an unpaired
     * release.
     */
    data class Swallow(val route: LiteralInputRoute, val generation: Long) : HoldDecision
}

/**
 * Per-route ledger of held keys and buttons for the literal input path.
 *
 * Every key/button press is recorded against the ROUTE that carried it, with
 * the dispatch generation of the batch that pressed it. Releases pair with
 * their press:
 *  - a release whose press is held on the SAME route is forwarded (paired);
 *  - a release whose press a route handoff already released is swallowed —
 *    the handoff synthesized that release on the press route;
 *  - a release for an item this session never saw pressed is forwarded
 *    (legacy passthrough, e.g. hardware keys pressed before the session).
 *
 * A route handoff ([heldForHandoff]/[markHandoffReleased]) turns every still
 * held entry of the OLD route into a synthesized release and marks it
 * handoff-released, which is what later releases of those keys match. Entries
 * leave the ledger only when a real release arrives or a fresh press
 * overwrites them; the tracked key/button spaces are bounded (Windows
 * virtual-key codes and mouse buttons), so the ledger cannot grow unbounded.
 */
internal class HeldKeyLedger {
    private class Hold(val route: LiteralInputRoute, val generation: Long) {
        var releasedByHandoff = false
    }

    /** keyCode -> hold, in first-press order. */
    private val keys = LinkedHashMap<Int, Hold>()

    /** button index -> hold, in first-press order. */
    private val buttons = LinkedHashMap<Int, Hold>()

    /**
     * One synthesized release for a held key/button: the release event plus
     * the dispatch generation its press arrived under.
     */
    data class HeldRelease(val event: SunshineInputEvent, val generation: Long)

    /**
     * Synthesized releases for everything still held on [route], buttons first
     * then keys, each in press order. Does not mutate — pair with
     * [markHandoffReleased] once the handoff owns the release.
     */
    fun heldForHandoff(route: LiteralInputRoute): List<HeldRelease> = buttons.mapNotNull { (button, hold) ->
        hold.takeIf { it.route == route && !it.releasedByHandoff }?.let {
            HeldRelease(SunshineInputEvent.Button(button, false), it.generation)
        }
    } + keys.mapNotNull { (code, hold) ->
        hold.takeIf { it.route == route && !it.releasedByHandoff }?.let {
            HeldRelease(SunshineInputEvent.Key(code, false), it.generation)
        }
    }

    /**
     * Record one event against its batch's route and decide whether it may
     * travel: presses update the ledger, releases pair with their press.
     */
    fun apply(route: LiteralInputRoute, event: SunshineInputEvent, generation: Long): HoldDecision = when (event) {
        is SunshineInputEvent.Key -> applyHold(keys, event.keyCode, event.pressed, route, generation)
        is SunshineInputEvent.Button -> applyHold(buttons, event.button, event.pressed, route, generation)
        else -> HoldDecision.Forward
    }

    private fun applyHold(
        held: MutableMap<Int, Hold>,
        code: Int,
        pressed: Boolean,
        route: LiteralInputRoute,
        generation: Long,
    ): HoldDecision {
        if (pressed) {
            held[code] = Hold(route, generation)
            return HoldDecision.Forward
        }
        val hold = held.remove(code) ?: return HoldDecision.Forward
        // Same-route releases are the normal paired case; anything else was
        // (or should have been) released on its press route by a handoff, and
        // must not surface as an unpaired release on this route.
        return if (hold.route == route && !hold.releasedByHandoff) {
            HoldDecision.Forward
        } else {
            HoldDecision.Swallow(hold.route, hold.generation)
        }
    }

    /**
     * Mark every still-held entry of [route] as released by handoff. Called
     * even when the releases could not be delivered (dead route): the ledger
     * mirrors the logical session input stream, and an undeliverable release
     * is reported as an unconfirmed handoff by the dispatcher instead.
     */
    fun markHandoffReleased(route: LiteralInputRoute) {
        (buttons.values + keys.values)
            .filter { it.route == route && !it.releasedByHandoff }
            .forEach { it.releasedByHandoff = true }
    }
}
