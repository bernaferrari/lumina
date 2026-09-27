package com.lumina.ui.viewmodel.session

import com.lumina.engine.sunshine.SunshineInputEvent
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Per-route held-state pairing: presses record their route and batch
 * generation; releases pair with their press; a route handoff synthesizes
 * releases for the old route's held state and marks it, so later releases of
 * those keys are swallowed instead of surfacing as unpaired releases.
 */
class HeldKeyLedgerTest {
    private val ledger = HeldKeyLedger()

    @Test fun pressesAndReleasesPairOnTheSameRoute() {
        assertEquals(HoldDecision.Forward, ledger.apply(LiteralInputRoute.SUNSHINE_STREAM, SunshineInputEvent.Key(0x41, true), 1))
        assertEquals(HoldDecision.Forward, ledger.apply(LiteralInputRoute.SUNSHINE_STREAM, SunshineInputEvent.Key(0x41, false), 2))
        // A second release is untracked and passes through (legacy behavior).
        assertEquals(HoldDecision.Forward, ledger.apply(LiteralInputRoute.SUNSHINE_STREAM, SunshineInputEvent.Key(0x41, false), 3))
    }

    @Test fun handoffReleasesCarryThePressGenerationInPressOrderButtonsFirst() {
        ledger.apply(LiteralInputRoute.SESSION_CONNECTION, SunshineInputEvent.Key(0x41, true), 2)
        ledger.apply(LiteralInputRoute.SESSION_CONNECTION, SunshineInputEvent.Button(1, true), 5)
        ledger.apply(LiteralInputRoute.SESSION_CONNECTION, SunshineInputEvent.Key(0x42, true), 9)

        val releases = ledger.heldForHandoff(LiteralInputRoute.SESSION_CONNECTION)

        assertEquals(
            listOf(
                HeldKeyLedger.HeldRelease(SunshineInputEvent.Button(1, false), 5),
                HeldKeyLedger.HeldRelease(SunshineInputEvent.Key(0x41, false), 2),
                HeldKeyLedger.HeldRelease(SunshineInputEvent.Key(0x42, false), 9),
            ),
            releases,
            "buttons first, then keys, each in press order, each with its press generation",
        )
    }

    @Test fun releasesAfterAHandoffAreSwallowedWithTheirPressRouteAndGeneration() {
        ledger.apply(LiteralInputRoute.SUNSHINE_STREAM, SunshineInputEvent.Key(0x41, true), 4)
        ledger.markHandoffReleased(LiteralInputRoute.SUNSHINE_STREAM)

        assertEquals(
            HoldDecision.Swallow(LiteralInputRoute.SUNSHINE_STREAM, 4),
            ledger.apply(LiteralInputRoute.SESSION_CONNECTION, SunshineInputEvent.Key(0x41, false), 7),
            "the release was already synthesized on the press route; it must not surface on the new route",
        )
    }

    @Test fun aFreshPressAfterAHandoffOverridesTheSwallowAnchor() {
        ledger.apply(LiteralInputRoute.SUNSHINE_STREAM, SunshineInputEvent.Key(0x41, true), 1)
        ledger.markHandoffReleased(LiteralInputRoute.SUNSHINE_STREAM)

        assertEquals(HoldDecision.Forward, ledger.apply(LiteralInputRoute.SESSION_CONNECTION, SunshineInputEvent.Key(0x41, true), 2))
        assertEquals(
            HoldDecision.Forward,
            ledger.apply(LiteralInputRoute.SESSION_CONNECTION, SunshineInputEvent.Key(0x41, false), 3),
            "the re-press pairs on its own route again",
        )
    }

    @Test fun handoffOnlyTouchesItsRoute() {
        ledger.apply(LiteralInputRoute.SESSION_CONNECTION, SunshineInputEvent.Key(0x41, true), 1)
        ledger.markHandoffReleased(LiteralInputRoute.SUNSHINE_STREAM)

        val releases = ledger.heldForHandoff(LiteralInputRoute.SESSION_CONNECTION)
        assertEquals(1, releases.size, "the engine route's held key survives a Sunshine handoff untouched")
        assertEquals(1L, releases.single().generation)
    }
}
