package com.lumina.ui.viewmodel.session

import com.lumina.engine.sunshine.SunshineInputEvent

/**
 * Identity of ONE literal-input backend instance. The route enum alone cannot
 * tell two native sessions apart: replacing Sunshine session A with Sunshine
 * session B (restart, reconnect) is a DIFFERENT backend whose held input must
 * not be conflated with A's — [sessionGeneration] distinguishes instances of
 * the same kind, and [sender] (compared by reference) distinguishes whole
 * controller/engine swaps. Cleanup releases always target the identity that
 * PRESSED the key, captured here at press time.
 */
internal data class InputRouteIdentity(val routeKind: LiteralInputRoute, val sessionGeneration: Long, val sender: Any?)

/** Cleanup releases are retried a bounded number of times, then abandoned to the route's own teardown. */
internal const val MAX_RELEASE_CLEANUP_ATTEMPTS = 3

/**
 * Per-backend-instance ledger of held keys and buttons for the literal input
 * path.
 *
 * STORAGE SHAPE. Unresolved holds are addressable by (backend identity +
 * space + code): each space is a map of `(identity, code) -> hold`, so a
 * press of the SAME code on a DIFFERENT backend adds a SECOND entry instead
 * of overwriting the first — both facts coexist until each resolves on its
 * own terms. A separate press-owner map (`(space, code) -> identity`) records
 * which backend's press a later physical key-up/button-up must pair with,
 * so the release routes to the OWNING backend (or is swallowed when the
 * owner's hold was already released by a handoff).
 *
 * Every key/button press is recorded against the IDENTITY that carried it,
 * with the dispatch generation of the batch that pressed it. The ledger is
 * planned before a batch travels and committed only from delivery truth:
 *
 *  - [plan] computes per-event verdicts and the mutations acceptance WOULD
 *    apply, without touching the ledger;
 *  - [commit] applies exactly the events known delivered. A release that did
 *    NOT deliver leaves its key held and marked `ReleaseUnresolved`, so the
 *    ledger never forgets a release the backend may still be holding — a
 *    later route-change cleanup synthesizes it again (bounded retries);
 *  - a planned-but-rejected batch commits nothing: the ledger stays exactly
 *    as it was.
 *
 * RELEASE OBLIGATION INVARIANTS. A hold's release obligation survives until
 * one of exactly three resolutions:
 *
 *  1. a release is CONFIRMED ACCEPTED by the backend instance that pressed
 *     the key (a paired delivery removes the hold, or a cleanup delivery
 *     confirms the synthesized release);
 *  2. the obligation is EXPLICITLY HANDED TO TEARDOWN — the original backend
 *     is unreachable (refused/dead): the entry is flagged handoff-released
 *     and the route's own teardown raises the held input. Partial cleanup
 *     failures stay in the ledger for a BOUNDED number of retries
 *     ([MAX_RELEASE_CLEANUP_ATTEMPTS]) and are then abandoned to teardown;
 *  3. never because ANOTHER CONNECTION received the same key — a fresh press
 *     on a new backend takes press OWNERSHIP of the code but leaves the old
 *     backend's unresolved obligation in place for its own cleanup.
 *
 * Releases pair with their press through the press-owner map:
 *  - a release whose code's owner is the SAME identity (and not
 *    handoff-released) is forwarded and, once delivered, removes the hold;
 *  - a release whose owner was already handoff-released is swallowed — the
 *    handoff synthesized that release on the press identity;
 *  - a release for a code with no owner (never pressed this session, or the
 *    owner's pair already completed) is forwarded (legacy passthrough, e.g.
 *    hardware keys pressed before the session).
 *
 * A route handoff ([heldForHandoff]/[markHandoffReleased]) turns every still
 * held entry of the OLD identity into a synthesized release and marks it
 * handoff-released, which is what later releases of those keys match. The
 * tracked key/button spaces are bounded (Windows virtual-key codes and mouse
 * buttons), so the ledger cannot grow unbounded.
 */
internal class HeldKeyLedger {
    internal enum class Space { KEYS, BUTTONS }

    private class Hold(val identity: InputRouteIdentity, val generation: Long) {
        /** A release was planned for this key but never confirmed delivered. */
        var releaseUnresolved = false

        /** A handoff/cleanup owns this key's release; later releases swallow. */
        var handoffReleased = false

        /** Failed cleanup attempts since the release became unresolved. */
        var cleanupAttempts = 0
    }

    /** (identity, keyCode) -> hold, in first-press order. Keying by identity too means a press on backend B never overwrites backend A's unresolved hold of the same code. */
    private val keys = LinkedHashMap<Pair<InputRouteIdentity, Int>, Hold>()

    /** (identity, button index) -> hold, in first-press order. */
    private val buttons = LinkedHashMap<Pair<InputRouteIdentity, Int>, Hold>()

    /**
     * (space, code) -> the backend identity whose press a later physical
     * release must pair with. Ownership moves on a fresh press; it says
     * nothing about OTHER identities' unresolved release obligations for
     * the same code, which live in the maps above.
     */
    private val pressOwners = HashMap<Pair<Space, Int>, InputRouteIdentity>()

    private fun space(space: Space): MutableMap<Pair<InputRouteIdentity, Int>, Hold> = when (space) {
        Space.KEYS -> keys
        Space.BUTTONS -> buttons
    }

    /**
     * One synthesized release for a held key/button: the release event plus
     * the dispatch generation its press arrived under.
     */
    data class HeldRelease(
        val event: SunshineInputEvent,
        val generation: Long,
        val identity: InputRouteIdentity,
        /** True when a previous release attempt never confirmed delivery. */
        val unresolved: Boolean,
    )

    /** One planned outcome per event; mutations are committed only by [commit]. */
    internal sealed interface Op {
        /** A press that travels; delivery records the hold. */
        data class Record(val space: Space, val code: Int) : Op

        /** A paired release that travels; delivery removes the hold. */
        data class Remove(val space: Space, val code: Int) : Op

        /** A release with nothing held (legacy passthrough) or a non-hold event: travels, no mutation. */
        data object Pass : Op

        /** Swallowed: its press was already released by a handoff; it must not travel. */
        data object Swallow : Op
    }

    /**
     * The planned verdicts and mutations for one batch against one identity.
     * Immutable snapshot: [commit] is the only way to apply it.
     */
    class LedgerPlan internal constructor(
        val identity: InputRouteIdentity,
        val generation: Long,
        internal val events: List<SunshineInputEvent>,
        internal val ops: List<Op>,
    ) {
        /** Indices of the events that may travel: everything not swallowed. */
        val admittedIndices: List<Int> = ops.indices.filter { ops[it] !is Op.Swallow }
    }

    /**
     * Compute the batch's verdicts and would-be mutations WITHOUT mutating
     * the ledger. Swallowed events never travel; presses record; paired
     * releases remove. Intra-batch sequences (press then release of the same
     * key) are simulated so a chord that presses and releases in one batch
     * plans as a net no-op.
     */
    fun plan(identity: InputRouteIdentity, events: List<SunshineInputEvent>, generation: Long): LedgerPlan {
        val ops = ArrayList<Op>(events.size)
        // Simulated overlay over the committed maps: a missing key reads the
        // committed hold; a null value is a simulated removal.
        val overlay = HashMap<Pair<Space, Int>, Hold?>()

        for (event in events) {
            when (event) {
                is SunshineInputEvent.Key -> planHold(overlay, ops, Space.KEYS, event.keyCode, event.pressed, identity, generation)
                is SunshineInputEvent.Button -> planHold(overlay, ops, Space.BUTTONS, event.button, event.pressed, identity, generation)
                else -> ops += Op.Pass
            }
        }
        return LedgerPlan(identity, generation, events, ops)
    }

    private fun planHold(
        overlay: MutableMap<Pair<Space, Int>, Hold?>,
        ops: MutableList<Op>,
        at: Space,
        code: Int,
        pressed: Boolean,
        identity: InputRouteIdentity,
        generation: Long,
    ) {
        if (pressed) {
            // The press takes OWNERSHIP of the code for this identity; any
            // OTHER identity's unresolved hold of the same code stays in the
            // committed maps for its own cleanup — both facts coexist.
            overlay[at to code] = Hold(identity, generation)
            ops += Op.Record(at, code)
            return
        }
        val hold = effectiveHold(overlay, at, code)
        // A release pairs only with the CURRENT OWNER's hold: same-identity
        // owners are the normal paired case; a handoff-released owner already
        // had its release synthesized on its press identity (swallow); an
        // absent owner is legacy passthrough. The owner's hold is what a
        // later physical key-up routes to, never another identity's
        // unresolved obligation for the same code.
        if (hold == null) {
            ops += Op.Pass
        } else if (hold.identity == identity && !hold.handoffReleased) {
            ops += Op.Remove(at, code)
            overlay[at to code] = null
        } else {
            ops += Op.Swallow
        }
    }

    /** The hold a planned release would pair with: the batch's own overlay first, then the committed owner's hold. */
    private fun effectiveHold(overlay: Map<Pair<Space, Int>, Hold?>, at: Space, code: Int): Hold? {
        val slot = at to code
        return if (overlay.containsKey(slot)) overlay[slot] else committedOwnerHold(at, code)
    }

    /** The hold of the identity that currently owns this code's press, if any. */
    private fun committedOwnerHold(at: Space, code: Int): Hold? = pressOwners[at to code]?.let { owner -> space(at)[owner to code] }

    /**
     * Apply [plan] for the first [deliveredEventCount] events of its batch
     * (batch order). A delivered press records its hold AND takes press
     * ownership of the code; a delivered release removes the pressing
     * identity's hold and its ownership. An UNDELIVERED release whose key is
     * still held keeps the hold and marks it `ReleaseUnresolved` — the
     * backend may still be holding the key, and only a later confirmed
     * cleanup clears it.
     */
    fun commit(plan: LedgerPlan, deliveredEventCount: Int = plan.ops.size) {
        require(deliveredEventCount in 0..plan.ops.size)
        for (index in plan.ops.indices) {
            val op = plan.ops[index]
            if (index < deliveredEventCount) {
                when (op) {
                    is Op.Record -> {
                        space(op.space)[plan.identity to op.code] = Hold(plan.identity, plan.generation)
                        pressOwners[op.space to op.code] = plan.identity
                    }

                    is Op.Remove -> {
                        // The release paired with THIS identity's press
                        // (Op.Remove is only planned for the owner); other
                        // identities' holds of the same code stay untouched.
                        val slot = op.space to op.code
                        if (pressOwners[slot] == plan.identity) pressOwners.remove(slot)
                        space(op.space).remove(plan.identity to op.code)
                    }

                    Op.Pass -> Unit
                    Op.Swallow -> Unit
                }
            } else if (op is Op.Remove) {
                space(op.space)[plan.identity to op.code]?.releaseUnresolved = true
            }
        }
    }

    /**
     * Synthesized releases for everything still held on [identity], buttons
     * first then keys, each in press order. Does not mutate — resolution is
     * explicit through [markHandoffReleased]/[markCleanupPartial].
     */
    fun heldForHandoff(identity: InputRouteIdentity): List<HeldRelease> = buttons.mapNotNull { (slot, hold) ->
        hold.takeIf { it.identity == identity && !it.handoffReleased }?.let {
            HeldRelease(SunshineInputEvent.Button(slot.second, false), it.generation, it.identity, it.releaseUnresolved)
        }
    } + keys.mapNotNull { (slot, hold) ->
        hold.takeIf { it.identity == identity && !it.handoffReleased }?.let {
            HeldRelease(SunshineInputEvent.Key(slot.second, false), it.generation, it.identity, it.releaseUnresolved)
        }
    }

    /**
     * Mark every still-held entry of [identity] as released by handoff: a
     * confirmed cleanup, a cleanup delegated to the identity's own teardown,
     * or an exhausted bounded retry. Later releases of those keys swallow.
     */
    fun markHandoffReleased(identity: InputRouteIdentity) {
        matching(identity).forEach {
            it.handoffReleased = true
            it.releaseUnresolved = false
        }
    }

    /**
     * Resolve a PARTIAL cleanup: the first [deliveredReleases] synthesized
     * releases (in [heldForHandoff] order) are confirmed delivered; the rest
     * stay held with an unresolved release and one more cleanup attempt
     * counted. Returns the highest attempt count among the kept entries, for
     * the caller's bounded-retry decision.
     */
    fun markCleanupPartial(identity: InputRouteIdentity, deliveredReleases: Int): Int {
        val matching = matching(identity)
        var attempts = 0
        matching.forEachIndexed { index, hold ->
            if (index < deliveredReleases) {
                hold.handoffReleased = true
                hold.releaseUnresolved = false
            } else {
                hold.cleanupAttempts++
                hold.releaseUnresolved = true
                attempts = maxOf(attempts, hold.cleanupAttempts)
            }
        }
        return attempts
    }

    /**
     * Identities that still own unreleased holds (any state), in press
     * order, excluding [exclude] (the identity about to carry the next
     * batch). This is the cleanup sweep set: the just-left identity plus any
     * older identity whose releases remain unresolved.
     */
    fun pendingCleanupIdentities(exclude: InputRouteIdentity?): List<InputRouteIdentity> = (buttons.values + keys.values)
        .asSequence()
        .filter { !it.handoffReleased && it.identity != exclude }
        .map { it.identity }
        .distinct()
        .toList()

    private fun matching(identity: InputRouteIdentity): List<Hold> =
        (buttons.values + keys.values).filter { it.identity == identity && !it.handoffReleased }
}
