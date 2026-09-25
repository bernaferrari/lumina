package com.lumina.ui.viewmodel

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * RVW-D: the user's video-off choice survives reconnects. connectInternal used
 * to reset sunshineVideoEnabled = true on every attempt, so an auto-reconnect
 * resurrected the stream the person had turned off; with the flag preserved,
 * the stream start path (which no-ops while sunshineVideoEnabled is false)
 * never auto-starts until the person re-enables video.
 */
class SunshineVideoReconnectPolicyTest {
    @Test fun videoTurnedOffSurvivesAReconnectAttempt() {
        assertFalse(
            nextSunshineVideoEnabled(
                previousValue = false,
                previousHostId = "cert_studio",
                nextHostId = "cert_studio",
                previousCompanionMode = true,
                nextCompanionMode = true,
                reconnecting = true,
            ),
        )
    }

    @Test fun videoTurnedOffSurvivesAManualRetryOfTheSameSession() {
        assertFalse(
            nextSunshineVideoEnabled(
                previousValue = false,
                previousHostId = "cert_studio",
                nextHostId = "cert_studio",
                previousCompanionMode = false,
                nextCompanionMode = false,
                reconnecting = false,
            ),
        )
    }

    @Test fun firstConnectForAHostDefaultsVideoOn() {
        assertTrue(
            nextSunshineVideoEnabled(
                previousValue = false,
                previousHostId = "",
                nextHostId = "cert_studio",
                previousCompanionMode = false,
                nextCompanionMode = true,
                reconnecting = false,
            ),
        )
    }

    @Test fun connectingToADifferentHostDefaultsVideoOn() {
        assertTrue(
            nextSunshineVideoEnabled(
                previousValue = false,
                previousHostId = "cert_studio",
                nextHostId = "cert_desk",
                previousCompanionMode = true,
                nextCompanionMode = true,
                reconnecting = false,
            ),
        )
    }

    @Test fun sessionKindFlipDefaultsVideoOn() {
        assertTrue(
            nextSunshineVideoEnabled(
                previousValue = false,
                previousHostId = "cert_studio",
                nextHostId = "cert_studio",
                previousCompanionMode = true,
                nextCompanionMode = false,
                reconnecting = false,
            ),
        )
    }

    @Test fun videoTurnedOnStaysOnEverywhere() {
        assertTrue(
            nextSunshineVideoEnabled(
                previousValue = true,
                previousHostId = "cert_studio",
                nextHostId = "cert_studio",
                previousCompanionMode = true,
                nextCompanionMode = true,
                reconnecting = true,
            ),
        )
    }
}
