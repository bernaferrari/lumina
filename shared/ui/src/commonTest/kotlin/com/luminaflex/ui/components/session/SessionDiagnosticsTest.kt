package com.luminaflex.ui.components.session

import com.luminaflex.domain.model.ConnectionStatus
import com.luminaflex.domain.model.ConnectivityPath
import com.luminaflex.domain.model.DiagnosticFailureCode
import com.luminaflex.domain.model.DiagnosticFrameAgeState
import com.luminaflex.domain.model.DiagnosticRecoveryState
import com.luminaflex.domain.model.HostRouteKind
import com.luminaflex.domain.model.StreamMetrics
import com.luminaflex.domain.model.VideoCodec
import com.luminaflex.engine.sunshine.SunshineSessionDiagnostic
import com.luminaflex.engine.sunshine.SunshineSessionDiagnosticCode
import com.luminaflex.engine.sunshine.SunshineStreamPhase
import com.luminaflex.engine.sunshine.SunshineStreamState
import com.luminaflex.ui.viewmodel.SessionUiState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SessionDiagnosticsTest {
    @Test
    fun inputFailureKeepsSafeRecoveryAndRouteLabels() {
        val report = sessionDiagnosticReportFor(
            SessionUiState(
                connectionPath = ConnectivityPath.MDNS,
                sunshineSelectedCodec = VideoCodec.H264,
                connectionStatus = ConnectionStatus.CONNECTED,
            ),
            SunshineStreamState(
                phase = SunshineStreamPhase.FAILED,
                diagnostic = SunshineSessionDiagnostic(SunshineSessionDiagnosticCode.INPUT_FAILURE),
            ),
        )

        assertEquals(HostRouteKind.LAN, report.route.kind)
        assertEquals(DiagnosticFailureCode.INPUT_FAILURE, report.recovery.code)
        assertEquals(DiagnosticRecoveryState.RECONNECT_REQUIRED, report.recovery.state)
        assertTrue(report.isActionable())
    }

    @Test
    fun observedFrameAgeIsBoundedToTypedFreshOrStaleState() {
        val fresh = sessionDiagnosticReportFor(
            SessionUiState(metrics = StreamMetrics(frameAgeMs = 42.0)),
            SunshineStreamState(),
        )
        val stale = sessionDiagnosticReportFor(
            SessionUiState(metrics = StreamMetrics(frameAgeMs = 2_000.0)),
            SunshineStreamState(),
        )

        assertEquals(DiagnosticFrameAgeState.FRESH, fresh.frame.state)
        assertEquals(DiagnosticFrameAgeState.STALE, stale.frame.state)
        assertTrue(stale.isActionable())
        assertFalse(fresh.isActionable())
    }

    @Test
    fun observedResolutionIsReportedOnlyAfterAFrameIsStreaming() {
        val connecting = sessionDiagnosticReportFor(
            SessionUiState(),
            SunshineStreamState(
                phase = SunshineStreamPhase.CONNECTING,
                width = 1920,
                height = 1080,
            ),
        )
        val streaming = sessionDiagnosticReportFor(
            SessionUiState(),
            SunshineStreamState(
                phase = SunshineStreamPhase.STREAMING,
                width = 1280,
                height = 720,
            ),
        )

        assertEquals(null, connecting.resolution.observed)
        assertEquals(1280, streaming.resolution.observed?.width)
        assertEquals(720, streaming.resolution.observed?.height)
    }
}
