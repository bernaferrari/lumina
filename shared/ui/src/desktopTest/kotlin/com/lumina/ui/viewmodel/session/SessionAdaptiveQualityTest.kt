package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.Capability
import com.lumina.engine.quality.QualityPreset
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.orbitmvi.orbit.OrbitContainerHost
import org.orbitmvi.orbit.orbitContainer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

@OptIn(ExperimentalCoroutinesApi::class)
class SessionAdaptiveQualityTest {
    private class Host(scope: CoroutineScope) : OrbitContainerHost<SessionUiState, SessionUiState, SessionSideEffect> {
        override val container = scope.orbitContainer<SessionUiState, SessionSideEffect>(SessionUiState())
    }

    @Test fun switchingPresetUpdatesTheLabelEvenWhenResolutionAndQualityRungStayTheSame() = runTest {
        val host = Host(backgroundScope)
        val runtime = SessionRuntime(backgroundScope, SessionRemoteIo())
        val engine = SessionFeatureTestEngine()
        runtime.engine = engine
        val quality = SessionAdaptiveQuality(host, runtime, { false })
        try {
            quality.setup(engine, Capability(), adaptiveEnabled = true, lockFrameRate = false)
            runCurrent()
            val automatic = host.container.stateFlow.value.performance.streamQualityLabel
            quality.setPreset(QualityPreset.QUALITY).join()
            runCurrent()
            val manual = host.container.stateFlow.value.performance.streamQualityLabel
            assertNotEquals(automatic, manual, "Choosing Quality must not leave an Auto label")
            quality.setPreset(QualityPreset.AUTO).join()
            runCurrent()
            assertEquals(automatic, host.container.stateFlow.value.performance.streamQualityLabel)
        } finally {
            quality.stop()
            runtime.scope.cancel()
        }
    }
}
