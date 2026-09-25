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
        // capability must survive that (RVW-DD) — delivery re-checks liveness.
        val caps = sessionControlCapabilities(
            snapshot = snapshot(supported = true),
            watchOnly = false,
            errorMessage = null,
            sunshineControllerAvailable = false,
            sunshineStreamLive = false,
            sunshineIdentityAvailable = false,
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
        fun caps(identity: Boolean, error: String?, controller: Boolean = true) = sessionControlCapabilities(
            snapshot = snapshot(supported = false),
            watchOnly = false,
            errorMessage = null,
            sunshineControllerAvailable = controller,
            sunshineStreamLive = false,
            sunshineIdentityAvailable = identity,
            sunshineError = error,
        )

        // Paired and error-free: the stream can still start, so input stands ready.
        assertTrue(caps(identity = true, error = null).literalInputEnabled)
        // Unpaired, errored, or controller-less: nothing can carry input.
        assertFalse(caps(identity = false, error = null).literalInputEnabled)
        assertFalse(caps(identity = true, error = "Sunshine could not be reached.").literalInputEnabled)
        assertFalse(caps(identity = true, error = null, controller = false).literalInputEnabled)
    }

    @Test fun substateDistinguishesConnectedControlsFromVideoThatIsNotThereYet() {
        assertNull(
            sunshineDeckSubstate(
                videoOnly = false,
                videoEnabled = true,
                identityAvailable = true,
                phase = SunshineStreamPhase.IDLE,
                error = null,
            ),
        )
        assertNull(
            sunshineDeckSubstate(
                videoOnly = true,
                videoEnabled = true,
                identityAvailable = true,
                phase = SunshineStreamPhase.STREAMING,
                error = null,
            ),
        )
        assertEquals(
            "Controls connected · Video not started",
            sunshineDeckSubstate(
                videoOnly = true,
                videoEnabled = true,
                identityAvailable = true,
                phase = SunshineStreamPhase.IDLE,
                error = null,
            ),
        )
        assertEquals(
            "Controls connected · Pairing required to start video",
            sunshineDeckSubstate(
                videoOnly = true,
                videoEnabled = true,
                identityAvailable = false,
                phase = SunshineStreamPhase.IDLE,
                error = null,
            ),
        )
        assertEquals(
            "Controls connected · Video unavailable",
            sunshineDeckSubstate(
                videoOnly = true,
                videoEnabled = true,
                identityAvailable = true,
                phase = SunshineStreamPhase.FAILED,
                error = null,
            ),
        )
        assertEquals(
            "Controls connected · Video unavailable",
            sunshineDeckSubstate(
                videoOnly = true,
                videoEnabled = true,
                identityAvailable = true,
                phase = SunshineStreamPhase.CONNECTING,
                error = "Sunshine could not be reached.",
            ),
        )
        assertEquals(
            "Controls connected · Video is turned off",
            sunshineDeckSubstate(
                videoOnly = true,
                videoEnabled = false,
                identityAvailable = true,
                phase = SunshineStreamPhase.IDLE,
                error = null,
            ),
        )
    }

    @Test fun videoOffCopyPromisesOnlyControlsTheSessionHas() {
        assertEquals(
            "You can still switch windows and use desktop actions.",
            videoOffEmptyStateBody(companionSupported = true),
        )
        assertEquals(
            "Turn video back on to see and control this computer.",
            videoOffEmptyStateBody(companionSupported = false),
        )
    }
}
