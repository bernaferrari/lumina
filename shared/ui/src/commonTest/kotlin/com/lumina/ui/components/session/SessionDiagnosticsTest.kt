package com.lumina.ui.components.session

import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.ConnectivityPath
import com.lumina.domain.model.DiagnosticFailureCode
import com.lumina.domain.model.DiagnosticFrameAgeState
import com.lumina.domain.model.DiagnosticRecoveryState
import com.lumina.domain.model.HostRouteKind
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.VideoCodec
import com.lumina.engine.sunshine.SunshineSessionDiagnostic
import com.lumina.engine.sunshine.SunshineSessionDiagnosticCode
import com.lumina.engine.sunshine.SunshineStreamPhase
import com.lumina.engine.sunshine.SunshineStreamState
import com.lumina.ui.viewmodel.SessionUiState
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
