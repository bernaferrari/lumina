package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.LuminaConfig
import com.lumina.eventlog.InteractionLogger
import com.lumina.eventlog.JsonlEventLogWriter
import com.lumina.plugins.DefaultPluginEventBus
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.orbitmvi.orbit.OrbitContainer
import org.orbitmvi.orbit.OrbitContainerHost
import org.orbitmvi.orbit.orbitContainer
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * A pinch reports a transform on every pointer event (60–120 Hz). Those must reach the
 * video canvas through the side-channel alone: copying the session's ~90-field UI state
 * per event recomposed the entire session screen while pinching.
 */
class SessionViewportControllerTest {
    @Test
    fun pinchUpdatesUseTheSideChannelAndNeverEmitSessionUiState() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val logFile = Files.createTempFile("lumina-viewport", ".jsonl")
        try {
            val host = object : OrbitContainerHost<SessionUiState, SessionUiState, SessionSideEffect> {
                override val container: OrbitContainer<SessionUiState, SessionUiState, SessionSideEffect> =
                    scope.orbitContainer(SessionUiState())
            }
            val config = FakeConfigRepository(LuminaConfig())
            val controller = SessionViewportController(
                host = host,
                scope = scope,
                configRepository = config,
                interactionLogger = InteractionLogger(JsonlEventLogWriter(logFile.toString()), config, DefaultPluginEventBus(), scope),
                frameProvider = { null },
            )
            val initial = host.container.stateFlow.value
            val emissions = mutableListOf<SessionUiState>()
            val watcher = scope.launch { host.container.stateFlow.collect { emissions += it } }
            delay(50)

            repeat(120) { i -> controller.updateViewportTransform(1f + i / 30f, i.toFloat(), -i.toFloat()) }
            // Synchronous: the gesture reads back exactly what it wrote, clamped to 1–4x.
            assertEquals(SessionViewportTransform(4f, 119f, -119f), controller.transform.value)
            delay(100)

            assertSame(initial, host.container.stateFlow.value, "A pinch must not copy SessionUiState")
            assertEquals(listOf(initial), emissions, "A pinch must not emit SessionUiState")

            controller.resetViewportTransform()
            assertEquals(SessionViewportTransform(), controller.transform.value, "Fit returns to the whole picture")
            watcher.cancel()
        } finally {
            scope.cancel()
            Files.deleteIfExists(logFile)
        }
    }
}
