package com.luminaflex.engine.sunshine

import com.luminaflex.domain.model.DiagnosticBuildAvailability
import com.luminaflex.domain.model.DiagnosticBuildCompatibility
import com.luminaflex.domain.model.DiagnosticCapability
import com.luminaflex.domain.model.DiagnosticCodecStatus
import com.luminaflex.domain.model.DiagnosticFailureCode
import com.luminaflex.domain.model.DiagnosticFrameAgeState
import com.luminaflex.domain.model.DiagnosticRemedy
import com.luminaflex.domain.model.HostPresence
import com.luminaflex.domain.model.HostRouteKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SunshineDiagnosticReportTest {
    @Test
    fun exportRedactsExceptionTextAndKeepsSafeFields() {
        val report = sunshineDiagnosticReport(
            SunshineDiagnosticReportInput(
                clientBuild = DiagnosticBuildAvailability.PRESENT,
                hostBuild = DiagnosticBuildAvailability.PRESENT,
                buildCompatibility = DiagnosticBuildCompatibility.COMPATIBLE,
                requestedCodec = "hevc",
                selectedCodec = "h264",
                availableCodecs = setOf("h264", "hevc"),
                presence = HostPresence.unknown(routeKind = HostRouteKind.TAILNET_UNKNOWN),
                frameAgeMs = 42.0,
                requestedWidth = 1920,
                requestedHeight = 1080,
                observedWidth = 1280,
                observedHeight = 720,
                decoderName = "c2.android.avc.decoder",
                encoderName = "host/encoder",
                failure = IllegalStateException(
                    "credential=top-secret endpoint=https://user:password@example.invalid content=private clipboard",
                ),
            ),
        )
        val exported = report.toSafeDiagnosticJson()

        assertEquals(DiagnosticCodecStatus.FALLBACK, report.codec.status)
        assertEquals(DiagnosticFrameAgeState.FRESH, report.frame.state)
        assertEquals(1920, report.resolution.requested?.width)
        assertEquals(720, report.resolution.observed?.height)
        assertEquals("c2.android.avc.decoder", report.codec.decoder)
        assertEquals(null, report.codec.encoder)
        assertTrue(exported.contains("TAILNET_UNKNOWN"))
        assertTrue(exported.contains("fallback"))
        assertFalse(exported.contains("top-secret"))
        assertFalse(exported.contains("example.invalid"))
        assertFalse(exported.contains("private clipboard"))
        assertFalse(exported.contains("password"))
    }

    @Test
    fun unavailableCodecProducesStableActionableGuidance() {
        val report = sunshineDiagnosticReport(
            SunshineDiagnosticReportInput(
                requestedCodec = "av1",
                availableCodecs = setOf("h264"),
                codecAvailabilityKnown = true,
                frameAgeMs = 2_000.0,
            ),
        )

        assertEquals(DiagnosticCodecStatus.UNAVAILABLE, report.codec.status)
        assertEquals(DiagnosticFailureCode.DECODER_UNSUPPORTED, report.recovery.code)
        assertEquals(listOf(DiagnosticRemedy.CHOOSE_SUPPORTED_CODEC), report.recovery.remedies)
        assertEquals(DiagnosticFrameAgeState.STALE, report.frame.state)
    }

    @Test
    fun unavailableCapabilityProducesPlatformGuidanceWithoutPlatformDetails() {
        val report = sunshineDiagnosticReport(
            SunshineDiagnosticReportInput(
                requestedCapability = SunshinePlaybackCapability.AUDIO,
                availableCapabilities = setOf(SunshinePlaybackCapability.VIDEO),
                failure = SunshineUnsupportedCapabilityException(
                    capability = SunshinePlaybackCapability.AUDIO,
                    platform = "private-platform",
                    operation = "secret audio endpoint",
                ),
            ),
        )
        val exported = report.toSafeDiagnosticJson()

        assertEquals(DiagnosticCapability.AUDIO, report.capability.requested)
        assertEquals(false, report.capability.available)
        assertEquals(DiagnosticFailureCode.UNSUPPORTED_CAPABILITY, report.recovery.code)
        assertEquals(listOf(DiagnosticRemedy.USE_SUPPORTED_PLATFORM), report.recovery.remedies)
        assertFalse(exported.contains("private-platform"))
        assertFalse(exported.contains("secret audio endpoint"))
    }

    @Test
    fun incompatibleBuildProducesUpdateGuidanceWithoutBuildIds() {
        val report = sunshineDiagnosticReport(
            SunshineDiagnosticReportInput(
                clientBuild = DiagnosticBuildAvailability.PRESENT,
                hostBuild = DiagnosticBuildAvailability.PRESENT,
                buildCompatibility = DiagnosticBuildCompatibility.INCOMPATIBLE,
            ),
        )

        assertEquals(DiagnosticFailureCode.BUILD_MISMATCH, report.recovery.code)
        assertEquals(listOf(DiagnosticRemedy.UPDATE_APP_AND_HOST), report.recovery.remedies)
        assertEquals("incompatible", report.build.compatibility.wireName)
    }
}
