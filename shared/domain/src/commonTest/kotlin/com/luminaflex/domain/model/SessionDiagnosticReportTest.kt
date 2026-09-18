package com.luminaflex.domain.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SessionDiagnosticReportTest {
    @Test
    fun reportShapeContainsOnlyStableTypedFields() {
        val report = SessionDiagnosticReport(
            build = DiagnosticBuildInfo(
                client = DiagnosticBuildAvailability.PRESENT,
                host = DiagnosticBuildAvailability.PRESENT,
                compatibility = DiagnosticBuildCompatibility.COMPATIBLE,
            ),
            codec = DiagnosticCodecInfo(
                requested = VideoCodec.AV1,
                selected = VideoCodec.H264,
                available = listOf(VideoCodec.H264, VideoCodec.VP9),
                status = DiagnosticCodecStatus.FALLBACK,
            ),
            route = DiagnosticRouteInfo(
                kind = HostRouteKind.TAILNET_UNKNOWN,
                presence = HostPresenceOutcome.AUTHENTICATED_REACHABLE,
            ),
            frame = DiagnosticFrameInfo(ageMs = 42, state = DiagnosticFrameAgeState.FRESH),
            recovery = DiagnosticRecoveryInfo(
                code = DiagnosticFailureCode.DECODER_UNSUPPORTED,
                state = DiagnosticRecoveryState.RETRY_AVAILABLE,
                remedies = listOf(DiagnosticRemedy.CHOOSE_SUPPORTED_CODEC),
            ),
        )

        assertEquals(1, report.schemaVersion)
        assertEquals("tailnet_unknown", report.route.kind.name.lowercase())
        assertEquals("choose_supported_codec", report.recovery.remedies.single().wireName)
    }

    @Test
    fun frameAgeCannotBeNegativeOrUnknownWhenObserved() {
        assertFailsWith<IllegalArgumentException> {
            DiagnosticFrameInfo(ageMs = -1, state = DiagnosticFrameAgeState.STALE)
        }
        assertFailsWith<IllegalArgumentException> {
            DiagnosticFrameInfo(ageMs = null, state = DiagnosticFrameAgeState.FRESH)
        }
    }

    @Test
    fun unavailableCapabilityHasStableGuidance() {
        val capability = DiagnosticCapabilityInfo(
            requested = DiagnosticCapability.AUDIO,
            available = false,
            remedy = DiagnosticRemedy.USE_SUPPORTED_PLATFORM,
        )

        assertEquals(false, capability.available)
        assertEquals("use_supported_platform", capability.remedy?.wireName)
    }
}
