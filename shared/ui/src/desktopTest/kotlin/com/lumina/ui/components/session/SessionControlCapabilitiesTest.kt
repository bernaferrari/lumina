package com.lumina.ui.components.session

import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.sunshine.SunshineStreamPhase
import com.lumina.ui.res.Res
import com.lumina.ui.res.sui_substate_connection_interrupted
import com.lumina.ui.res.sui_substate_pairing_required
import com.lumina.ui.res.sui_substate_ready_to_connect
import com.lumina.ui.res.sui_substate_stream_stopped
import com.lumina.ui.res.sui_substate_video_interrupted
import com.lumina.ui.res.sui_substate_video_off
import com.lumina.ui.res.sui_substate_video_unavailable
import com.lumina.ui.res.sui_video_off_body_companion
import com.lumina.ui.res.sui_video_off_body_sunshine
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
        )
        assertFalse(caps.literalInputEnabled)
        assertFalse(caps.semanticActionsEnabled)
    }

    @Test fun companionRefreshFailureKeepsLiveSunshineInputButDisablesSemanticActions() {
        val caps = sessionControlCapabilities(
            snapshot = snapshot(supported = true),
            watchOnly = false,
            errorMessage = "Couldn’t update desktop controls.",
            sunshineControllerAvailable = true,
            sunshineStreamLive = true,
        )
        assertTrue(caps.literalInputEnabled, "A companion refresh error cannot disable a healthy stream's raw input")
        assertFalse(caps.semanticActionsEnabled)
    }

    @Test fun companionRefreshFailureKeepsTheAuthenticatedInputRoute() {
        fun caps(watchOnly: Boolean = false, connected: Boolean = true) = sessionControlCapabilities(
            snapshot = snapshot(supported = true),
            watchOnly = watchOnly,
            errorMessage = "Couldn’t update desktop controls.",
            sunshineControllerAvailable = false,
            sunshineStreamLive = false,
            sessionConnectionAvailable = connected,
        )
        assertTrue(caps().literalInputEnabled, "Authenticated input does not depend on companion metadata")
        assertFalse(caps().semanticActionsEnabled)
        assertFalse(caps(watchOnly = true).literalInputEnabled, "View-only permission still blocks input")
        assertFalse(caps(connected = false).literalInputEnabled, "No live route still means no raw input")
    }

    @Test fun sunshineOnlyInputNeedsItsStreamLive() {
        fun caps(controller: Boolean = true, sessionConnection: Boolean = false) = sessionControlCapabilities(
            snapshot = snapshot(supported = false),
            watchOnly = false,
            errorMessage = null,
            sunshineControllerAvailable = controller,
            sunshineStreamLive = false,
            sessionConnectionAvailable = sessionConnection,
        )

        // A configured controller alone cannot carry input before its stream is live.
        assertFalse(caps().literalInputEnabled)
        assertFalse(caps(controller = false).literalInputEnabled)
        assertTrue(caps(sessionConnection = true).literalInputEnabled)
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
            Res.string.sui_substate_video_interrupted,
            substate(videoOnly = true, phase = SunshineStreamPhase.STREAMING, videoStalled = true),
        )
        assertEquals(
            Res.string.sui_substate_video_interrupted,
            substate(videoOnly = false, companionControls = true, phase = SunshineStreamPhase.STREAMING, videoStalled = true),
        )
        assertNull(substate(videoOnly = true, phase = SunshineStreamPhase.STREAMING))
        // Companion controls with the video off or failed: they stay connected.
        assertEquals(
            Res.string.sui_substate_video_off,
            substate(videoOnly = false, companionControls = true, videoEnabled = false),
        )
        assertEquals(
            Res.string.sui_substate_video_unavailable,
            substate(videoOnly = false, companionControls = true, phase = SunshineStreamPhase.FAILED),
        )
        assertEquals(
            Res.string.sui_substate_video_unavailable,
            substate(videoOnly = false, companionControls = true, error = "Sunshine could not be reached."),
        )
        // Companion-capable, video still connecting: the header spinner covers it.
        assertNull(substate(videoOnly = false, companionControls = true))
        // Sunshine-only: nothing is connected before the stream exists.
        assertEquals(Res.string.sui_substate_stream_stopped, substate(videoOnly = true, videoEnabled = false))
        assertEquals(Res.string.sui_substate_connection_interrupted, substate(videoOnly = true, phase = SunshineStreamPhase.FAILED))
        assertEquals(Res.string.sui_substate_connection_interrupted, substate(videoOnly = true, error = "Sunshine could not be reached."))
        assertEquals(Res.string.sui_substate_pairing_required, substate(videoOnly = true, identityAvailable = false))
        assertEquals(Res.string.sui_substate_ready_to_connect, substate(videoOnly = true))
    }

    @Test fun videoOffCopyPromisesOnlyControlsTheSessionHas() {
        assertEquals(
            Res.string.sui_video_off_body_companion,
            videoOffEmptyStateBody(companionSupported = true),
        )
        assertEquals(
            Res.string.sui_video_off_body_sunshine,
            videoOffEmptyStateBody(companionSupported = false),
        )
    }
}
