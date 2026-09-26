package com.lumina.ui.components.session

import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.sunshine.SunshineStreamPhase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure predicate tests for the deck's split capability gate (RVW-A): the old
 * single `enabled` (snapshot.supported && !watchOnly && error-free) conflated
 * companion-API actions with literal keyboard/pointer input, so a Sunshine-only
 * session could show video but never type or click.
 */
class SessionControlCapabilitiesTest {
    private fun snapshot(supported: Boolean) = DesktopCompanionSnapshot(schema = 1, supported = supported, videoEnabled = true)

    @Test fun sunshineOnlySessionWithALiveStreamCanTypeButHasNoSemanticActions() {
        val caps = sessionControlCapabilities(
            snapshot = snapshot(supported = false),
            watchOnly = false,
            errorMessage = null,
            sunshineControllerAvailable = true,
            sunshineStreamLive = true,
            sunshineIdentityAvailable = true,
        )
        assertTrue(caps.literalInputEnabled, "A live Sunshine stream must carry clicks and typing")
        assertFalse(caps.semanticActionsEnabled, "No companion API means no window/workspace actions")
    }

    @Test fun companionSessionKeepsBothKindsOfInputWithoutASunshineStream() {
        // Video turned off stops the stream; a companion session's input
        // capability must survive that (RVW-DD) — the session connection carries it.
        val caps = sessionControlCapabilities(
            snapshot = snapshot(supported = true),
            watchOnly = false,
            errorMessage = null,
            sunshineControllerAvailable = false,
            sunshineStreamLive = false,
            sunshineIdentityAvailable = false,
            sessionConnectionAvailable = true,
        )
        assertTrue(caps.literalInputEnabled)
        assertTrue(caps.semanticActionsEnabled)
    }

    @Test fun watchOnlyRejectsBothKindsOfControl() {
        val caps = sessionControlCapabilities(
            snapshot = snapshot(supported = true),
            watchOnly = true,
            errorMessage = null,
            sunshineControllerAvailable = true,
            sunshineStreamLive = true,
            sunshineIdentityAvailable = true,
        )
        assertFalse(caps.literalInputEnabled)
        assertFalse(caps.semanticActionsEnabled)
    }

    @Test fun blockingErrorMessageDisablesBothKindsOfControl() {
        val caps = sessionControlCapabilities(
            snapshot = snapshot(supported = true),
            watchOnly = false,
            errorMessage = "Couldn’t update desktop controls.",
            sunshineControllerAvailable = true,
            sunshineStreamLive = true,
            sunshineIdentityAvailable = true,
        )
        assertFalse(caps.literalInputEnabled)
        assertFalse(caps.semanticActionsEnabled)
    }

    @Test fun sunshineOnlyInputNeedsItsStreamLiveOrStartable() {
        fun caps(identity: Boolean, error: String?, controller: Boolean = true, sessionConnection: Boolean = false) =
            sessionControlCapabilities(
                snapshot = snapshot(supported = false),
                watchOnly = false,
                errorMessage = null,
                sunshineControllerAvailable = controller,
                sunshineStreamLive = false,
                sunshineIdentityAvailable = identity,
                sunshineError = error,
                sessionConnectionAvailable = sessionConnection,
            )

        // Paired and error-free: the stream can still start, so input stands ready.
        assertTrue(caps(identity = true, error = null).literalInputEnabled)
        // Unpaired, errored, or controller-less: nothing can carry input.
        assertFalse(caps(identity = false, error = null).literalInputEnabled)
        assertFalse(caps(identity = true, error = "Sunshine could not be reached.").literalInputEnabled)
        assertFalse(caps(identity = true, error = null, controller = false).literalInputEnabled)
    }

    @Test fun theSessionConnectionAloneCarriesLiteralInput() {
        // A Sunshine-less companion session: unpaired, no stream, yet input rides
        // the authenticated session connection (video-free companion route).
        val caps = sessionControlCapabilities(
            snapshot = snapshot(supported = true),
            watchOnly = false,
            errorMessage = null,
            sunshineControllerAvailable = true,
            sunshineStreamLive = false,
            sunshineIdentityAvailable = false,
            sessionConnectionAvailable = true,
        )
        assertTrue(caps.literalInputEnabled)
    }

    @Test fun substateTellsTheTruthAboutWhatIsConnected() {
        fun substate(
            videoOnly: Boolean,
            companionControls: Boolean = false,
            videoEnabled: Boolean = true,
            identityAvailable: Boolean = true,
            phase: SunshineStreamPhase = SunshineStreamPhase.IDLE,
            error: String? = null,
            videoStalled: Boolean = false,
        ) = sunshineDeckSubstate(videoOnly, companionControls, videoEnabled, identityAvailable, phase, error, videoStalled)

        // A live stall (frames stopped, connection still up) outranks "Connected".
        assertEquals(
            "Video interrupted",
            substate(videoOnly = true, phase = SunshineStreamPhase.STREAMING, videoStalled = true),
        )
        assertEquals(
            "Desktop controls connected · Video interrupted",
            substate(videoOnly = false, companionControls = true, phase = SunshineStreamPhase.STREAMING, videoStalled = true),
        )
        assertEquals("Connected", substate(videoOnly = true, phase = SunshineStreamPhase.STREAMING))
        // Companion controls with the video off or failed: they stay connected.
        assertEquals(
            "Desktop controls connected · Video off",
            substate(videoOnly = false, companionControls = true, videoEnabled = false),
        )
        assertEquals(
            "Desktop controls connected · Video unavailable",
            substate(videoOnly = false, companionControls = true, phase = SunshineStreamPhase.FAILED),
        )
        assertEquals(
            "Desktop controls connected · Video unavailable",
            substate(videoOnly = false, companionControls = true, error = "Sunshine could not be reached."),
        )
        // Companion-capable, video still connecting: the header spinner covers it.
        assertNull(substate(videoOnly = false, companionControls = true))
        // Sunshine-only: nothing is connected before the stream exists.
        assertEquals("Stream stopped", substate(videoOnly = true, videoEnabled = false))
        assertEquals("Connection interrupted", substate(videoOnly = true, phase = SunshineStreamPhase.FAILED))
        assertEquals("Connection interrupted", substate(videoOnly = true, error = "Sunshine could not be reached."))
        assertEquals("Pairing required to continue", substate(videoOnly = true, identityAvailable = false))
        assertEquals("Ready to connect", substate(videoOnly = true))
    }

    @Test fun videoOffCopyPromisesOnlyControlsTheSessionHas() {
        assertEquals(
            "You can still switch windows, use desktop actions, and type.",
            videoOffEmptyStateBody(companionSupported = true),
        )
        assertEquals(
            "Turn video back on to see and control this computer.",
            videoOffEmptyStateBody(companionSupported = false),
        )
    }
}
