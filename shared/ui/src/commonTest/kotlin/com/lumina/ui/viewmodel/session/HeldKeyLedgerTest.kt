package com.lumina.ui.viewmodel.session

import com.lumina.engine.sunshine.SunshineInputEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Per-identity held-state pairing: presses record their backend identity and
 * batch generation; releases pair with their press; a route handoff
 * synthesizes releases for the old identity's held state and marks it, so
 * later releases of those keys are swallowed instead of surfacing as
 * unpaired releases. The ledger plans before a batch travels and commits
 * only from delivery truth: a rejected batch commits nothing, and a
 * partially delivered release keeps its key held with an unresolved release.
 */
class HeldKeyLedgerTest {
    private val ledger = HeldKeyLedger()
    private val sunshineA = InputRouteIdentity(LiteralInputRoute.SUNSHINE_STREAM, sessionGeneration = 1, sender = Any())
    private val sunshineB = InputRouteIdentity(LiteralInputRoute.SUNSHINE_STREAM, sessionGeneration = 2, sender = sunshineA.sender)
    private val engineA = InputRouteIdentity(LiteralInputRoute.SESSION_CONNECTION, sessionGeneration = 0, sender = Any())
    private val engineB = InputRouteIdentity(LiteralInputRoute.SESSION_CONNECTION, sessionGeneration = 0, sender = Any())

    @Test fun pressesAndReleasesPairOnTheSameIdentity() {
        val plan = ledger.plan(sunshineA, listOf(SunshineInputEvent.Key(0x41, true)), 1)
        ledger.commit(plan)
        val release = ledger.plan(sunshineA, listOf(SunshineInputEvent.Key(0x41, false)), 2)
        ledger.commit(release)
        // A second release is untracked and passes through (legacy behavior).
        val stray = ledger.plan(sunshineA, listOf(SunshineInputEvent.Key(0x41, false)), 3)
        assertEquals(listOf(0), stray.admittedIndices, "an untracked release still travels")
        assertTrue(ledger.heldForHandoff(sunshineA).isEmpty(), "the paired release removed the hold")
    }

    @Test fun plannedButUncommittedBatchesLeaveTheLedgerUntouched() {
        val plan = ledger.plan(sunshineA, listOf(SunshineInputEvent.Key(0x41, true)), 1)
        assertTrue(ledger.heldForHandoff(sunshineA).isEmpty(), "a rejected batch records nothing")
        ledger.commit(plan)
        assertEquals(1, ledger.heldForHandoff(sunshineA).size)
    }

    @Test fun handoffReleasesCarryThePressGenerationInPressOrderButtonsFirst() {
        ledger.commit(ledger.plan(engineA, listOf(SunshineInputEvent.Key(0x41, true)), 2))
        ledger.commit(ledger.plan(engineA, listOf(SunshineInputEvent.Button(1, true)), 5))
        ledger.commit(ledger.plan(engineA, listOf(SunshineInputEvent.Key(0x42, true)), 9))

        val releases = ledger.heldForHandoff(engineA)

        assertEquals(
            listOf(
                HeldKeyLedger.HeldRelease(SunshineInputEvent.Button(1, false), 5, engineA, unresolved = false),
                HeldKeyLedger.HeldRelease(SunshineInputEvent.Key(0x41, false), 2, engineA, unresolved = false),
                HeldKeyLedger.HeldRelease(SunshineInputEvent.Key(0x42, false), 9, engineA, unresolved = false),
            ),
            releases,
            "buttons first, then keys, each in press order, each with its press identity and generation",
        )
    }

    @Test fun releasesAfterAHandoffAreSwallowedWithTheirPressIdentityAndGeneration() {
        ledger.commit(ledger.plan(sunshineA, listOf(SunshineInputEvent.Key(0x41, true)), 4))
        ledger.markHandoffReleased(sunshineA)

        val plan = ledger.plan(engineA, listOf(SunshineInputEvent.Key(0x41, false)), 7)
        assertTrue(plan.admittedIndices.isEmpty(), "the release was already synthesized on its press identity; it must not travel")
    }

    @Test fun aFreshPressAfterAHandoffOverridesTheSwallowAnchor() {
        ledger.commit(ledger.plan(sunshineA, listOf(SunshineInputEvent.Key(0x41, true)), 1))
        ledger.markHandoffReleased(sunshineA)

        ledger.commit(ledger.plan(engineA, listOf(SunshineInputEvent.Key(0x41, true)), 2))
        val release = ledger.plan(engineA, listOf(SunshineInputEvent.Key(0x41, false)), 3)
        assertEquals(listOf(0), release.admittedIndices, "the re-press pairs on its own identity again")
        ledger.commit(release)
        assertTrue(ledger.heldForHandoff(engineA).isEmpty())
    }

    @Test fun handoffOnlyTouchesItsIdentity() {
        ledger.commit(ledger.plan(engineA, listOf(SunshineInputEvent.Key(0x41, true)), 1))
        ledger.markHandoffReleased(sunshineB)

        assertEquals(1, ledger.heldForHandoff(engineA).size, "another identity’s handoff survives untouched")
        assertEquals(1L, ledger.heldForHandoff(engineA).single().generation)
    }

    @Test fun sameRouteKindDifferentSessionGenerationIsADifferentIdentity() {
        ledger.commit(ledger.plan(sunshineA, listOf(SunshineInputEvent.Key(0x41, true)), 1))
        ledger.commit(ledger.plan(sunshineB, listOf(SunshineInputEvent.Key(0x42, true)), 2))

        val releasesA = ledger.heldForHandoff(sunshineA)
        val releasesB = ledger.heldForHandoff(sunshineB)
        assertEquals(listOf(sunshineA), releasesA.map { it.identity }, "session A's hold is not session B's")
        assertEquals(listOf(sunshineB), releasesB.map { it.identity })

        assertEquals(
            listOf(sunshineA, sunshineB),
            ledger.pendingCleanupIdentities(exclude = null),
            "both backend instances owe cleanup",
        )
    }

    @Test fun sameRouteKindDifferentSenderIsADifferentIdentity() {
        ledger.commit(ledger.plan(engineA, listOf(SunshineInputEvent.Key(0x41, true)), 1))
        ledger.commit(ledger.plan(engineB, listOf(SunshineInputEvent.Button(0, true)), 2))

        assertEquals(1, ledger.heldForHandoff(engineA).size)
        assertEquals(1, ledger.heldForHandoff(engineB).size)
    }

    @Test fun anUndeliveredReleaseKeepsItsHoldMarkedUnresolved() {
        ledger.commit(ledger.plan(sunshineA, listOf(SunshineInputEvent.Key(0xA0, true)), 1))
        val release = ledger.plan(sunshineA, listOf(SunshineInputEvent.Key(0xA0, false)), 2)

        // The send failed before anything reached the backend.
        ledger.commit(release, deliveredEventCount = 0)

        val held = ledger.heldForHandoff(sunshineA)
        assertEquals(1, held.size, "the ledger never forgets an unresolved release")
        assertTrue(held.single().unresolved, "the held key is flagged release-unresolved for cleanup retry")
    }

    @Test fun anIntraBatchPairCommitsAsANetNoOpWhenFullyDelivered() {
        val chord = listOf(SunshineInputEvent.Key(0x11, true), SunshineInputEvent.Key(0x11, false))
        val plan = ledger.plan(sunshineA, chord, 1)
        assertEquals(listOf(0, 1), plan.admittedIndices)
        ledger.commit(plan)
        assertTrue(ledger.heldForHandoff(sunshineA).isEmpty(), "press and release cancelled out")
    }

    @Test fun aPartiallyDeliveredPairKeepsThePressHeldUnresolved() {
        val chord = listOf(SunshineInputEvent.Key(0x11, true), SunshineInputEvent.Key(0x11, false))
        val plan = ledger.plan(sunshineA, chord, 1)
        ledger.commit(plan, deliveredEventCount = 1)

        val held = ledger.heldForHandoff(sunshineA)
        assertEquals(1, held.size, "the press landed but its release did not")
        assertTrue(held.single().unresolved)
    }

    @Test fun swallowedReleasesKeepTheirSlotWhileLaterEventsStillTravel() {
        ledger.commit(ledger.plan(sunshineA, listOf(SunshineInputEvent.Key(0x41, true)), 1))
        ledger.markHandoffReleased(sunshineA)

        val batch = listOf(
            SunshineInputEvent.Key(0x41, false), // swallowed: press was handoff-released
            SunshineInputEvent.MoveRelative(1f, 0f), // travels
        )
        val plan = ledger.plan(engineA, batch, 2)
        assertEquals(listOf(1), plan.admittedIndices, "only the unpaired release is dropped")
    }

    @Test fun partialCleanupKeepsUndeliveredReleasesForBoundedRetry() {
        ledger.commit(ledger.plan(sunshineA, listOf(SunshineInputEvent.Key(0x41, true), SunshineInputEvent.Key(0x42, true)), 1))
        val releases = ledger.heldForHandoff(sunshineA)
        assertEquals(2, releases.size)

        // First synthesized release delivered, second not.
        val attempts = ledger.markCleanupPartial(sunshineA, deliveredReleases = 1)

        assertEquals(1, attempts, "the kept entry counts its first cleanup attempt")
        val kept = ledger.heldForHandoff(sunshineA)
        assertEquals(listOf(SunshineInputEvent.Key(0x42, false)), kept.map { it.event }, "only the delivered release resolved")
        assertTrue(kept.single().unresolved)
        assertEquals(listOf(sunshineA), ledger.pendingCleanupIdentities(exclude = engineA), "the identity stays pending")

        ledger.markHandoffReleased(sunshineA)
        assertTrue(ledger.heldForHandoff(sunshineA).isEmpty(), "an exhausted retry resolves the entries")
        assertTrue(ledger.pendingCleanupIdentities(exclude = null).isEmpty())
    }

    @Test fun pendingCleanupExcludesTheIdentityAboutToCarryTheBatch() {
        ledger.commit(ledger.plan(sunshineA, listOf(SunshineInputEvent.Key(0x41, true)), 1))
        ledger.commit(ledger.plan(engineA, listOf(SunshineInputEvent.Key(0x42, true)), 2))

        assertEquals(
            listOf(sunshineA),
            ledger.pendingCleanupIdentities(exclude = engineA),
            "the identity carrying the next batch is not cleaned up",
        )
    }

    /**
     * Defect (b) at the storage level: a re-press of the SAME code on
     * backend B must coexist with A's unresolved release obligation — B
     * owns the next release; A's entry stays for its own cleanup. Pre-fix
     * the single code-keyed slot let B's press overwrite A's obligation.
     */
    @Test fun aRePressOnAnotherBackendKeepsTheOldBackendsUnresolvedObligationAndOwnsTheNextRelease() {
        ledger.commit(ledger.plan(engineA, listOf(SunshineInputEvent.Key(0x5B, true)), 1))
        // The release on A never confirmed delivery.
        ledger.commit(ledger.plan(engineA, listOf(SunshineInputEvent.Key(0x5B, false)), 2), deliveredEventCount = 0)

        // B presses the SAME code: both facts must coexist.
        ledger.commit(ledger.plan(engineB, listOf(SunshineInputEvent.Key(0x5B, true)), 3))

        assertEquals(1, ledger.heldForHandoff(engineA).size, "A's unresolved release obligation survives B's press")
        assertTrue(ledger.heldForHandoff(engineA).single().unresolved)
        assertEquals(1, ledger.heldForHandoff(engineB).size, "B's press is recorded on its own identity")

        // The physical release pairs with B — the owner — not with A's entry.
        val release = ledger.plan(engineB, listOf(SunshineInputEvent.Key(0x5B, false)), 4)
        assertEquals(listOf(0), release.admittedIndices, "the key-up routes to the owning backend")
        ledger.commit(release)
        assertTrue(ledger.heldForHandoff(engineB).isEmpty())
        assertEquals(1, ledger.heldForHandoff(engineA).size, "A's obligation is untouched by B's completed pair")
        assertEquals(listOf(engineA), ledger.pendingCleanupIdentities(exclude = engineB))
    }
}
