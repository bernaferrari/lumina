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
import com.lumina.ui.viewmodel.SessionConnectionState
import com.lumina.ui.viewmodel.SessionPerformanceState
import com.lumina.ui.viewmodel.SessionUiState
import com.lumina.ui.viewmodel.SessionVideoState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SessionDiagnosticsTest {
    private fun report(state: SessionUiState, sunshine: SunshineStreamState) =
        sessionDiagnosticReportFor(state.connection, state.performance, state.video, sunshine)

    @Test
    fun inputFailureKeepsSafeRecoveryAndRouteLabels() {
        val report = report(
            SessionUiState(
                connection = SessionConnectionState(
                    connectionPath = ConnectivityPath.MDNS,
                    connectionStatus = ConnectionStatus.CONNECTED,
                ),
                video = SessionVideoState(
                    sunshineSelectedCodec = VideoCodec.H264,
                ),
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
        val fresh = report(
            SessionUiState(
                performance = SessionPerformanceState(
                    metrics = StreamMetrics(frameAgeMs = 42.0),
                ),
            ),
            SunshineStreamState(),
        )
        val stale = report(
            SessionUiState(
                performance = SessionPerformanceState(
                    metrics = StreamMetrics(frameAgeMs = 2_000.0),
                ),
            ),
            SunshineStreamState(),
        )

        assertEquals(DiagnosticFrameAgeState.FRESH, fresh.frame.state)
        assertEquals(DiagnosticFrameAgeState.STALE, stale.frame.state)
        assertTrue(stale.isActionable())
        assertFalse(fresh.isActionable())
    }

    @Test
    fun observedResolutionIsReportedOnlyAfterAFrameIsStreaming() {
        val connecting = report(
            SessionUiState(),
            SunshineStreamState(
                phase = SunshineStreamPhase.CONNECTING,
                width = 1920,
                height = 1080,
            ),
        )
        val streaming = report(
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
