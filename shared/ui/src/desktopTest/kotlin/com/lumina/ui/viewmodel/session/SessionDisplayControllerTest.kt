package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.RemoteDisplay
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.TransportType
import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.ClipboardPayload
import com.lumina.engine.protocol.FileTransferHandle
import com.lumina.engine.protocol.FileTransferRequest
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.VideoFrame
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_showing
import com.lumina.ui.res.session_display_switch_failed
import com.lumina.ui.text.uiText
import com.lumina.ui.viewmodel.SessionConnectionState
import com.lumina.ui.viewmodel.SessionDisplayState
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.orbitmvi.orbit.OrbitContainer
import org.orbitmvi.orbit.OrbitContainerHost
import org.orbitmvi.orbit.orbitContainer
import org.orbitmvi.orbit.syntax.Syntax
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Actual Orbit intents/state/effects; the remote protocol boundary is an in-memory adapter. */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionDisplayControllerTest {
    private val displays = listOf(
        RemoteDisplay(index = 2, width = 1920, height = 1080, name = "Main"),
        RemoteDisplay(index = 7, width = 2560, height = 1440, name = "Studio"),
    )
    private val initial = SessionUiState(
        connection = SessionConnectionState(
            hostId = "office",
            connectionStatus = ConnectionStatus.CONNECTED,
        ),
        display = SessionDisplayState(
            displays = displays,
            selectedDisplayIndex = 2,
            selectedDisplayName = "Main",
            displayPickerVisible = true,
        ),
    )
    private val failure = SessionSideEffect.ShowToast(uiText(Res.string.session_display_switch_failed))

    private class Host(scope: CoroutineScope, initial: SessionUiState) :
        OrbitContainerHost<SessionUiState, SessionUiState, SessionSideEffect> {
        override val container: OrbitContainer<SessionUiState, SessionUiState, SessionSideEffect> = scope.orbitContainer(initial)
        val executions = mutableListOf<IntentExecution>()

        // Orbit's returned tracking Job does not expose intent cancellation.
        // Observe the actual execution while retaining the default container path.
        override fun intent(registerIdling: Boolean, transformer: suspend Syntax<SessionUiState, SessionSideEffect>.() -> Unit): Job =
            super.intent(registerIdling) {
                val execution = IntentExecution(requireNotNull(currentCoroutineContext()[Job]))
                executions += execution
                execution.job.invokeOnCompletion { execution.completionCause = it }
                transformer()
            }

        fun replaceState(next: SessionUiState) = intent { reduce { next } }
    }

    private data class IntentExecution(val job: Job, var completionCause: Throwable? = null)

    private class Engine(private val select: suspend (Int) -> Result<Unit> = { Result.success(Unit) }) : ProtocolEngine {
        val selections = mutableListOf<Int>()
        override var sessionGeneration: Long = 1L
        override val transport = TransportType.QUIC
        override var isConnected = true
        override suspend fun connect(session: NegotiatedSession) = Result.success(Unit)
        override suspend fun disconnect() = Result.success(Unit)
        override fun observeVideoFrames() = emptyFlow<VideoFrame>()
        override fun observeMetrics() = emptyFlow<StreamMetrics>()
        override suspend fun sendInputEvent(event: InputEvent) = Result.success(Unit)
        override suspend fun sendClipboard(data: ClipboardPayload) = Result.success(Unit)
        override suspend fun requestFileTransfer(request: FileTransferRequest) = Result.success(FileTransferHandle("unused", 0))
        override suspend fun startAudio() = Result.success(Unit)
        override suspend fun stopAudio() = Result.success(Unit)
        override suspend fun sendAudioFrame(frame: AudioFrame) = Result.success(Unit)
        override suspend fun selectDisplay(index: Int): Result<Unit> {
            selections += index
            return select(index)
        }
    }

    private class Fixture(
        val host: Host,
        val controller: SessionDisplayController,
        val effects: List<SessionSideEffect>,
        var engine: Engine?,
    )

    private suspend fun TestScope.withController(
        state: SessionUiState = initial,
        engine: Engine? = Engine(),
        assertions: suspend (Fixture) -> Unit,
    ) {
        val host = Host(backgroundScope, state)
        val effects = mutableListOf<SessionSideEffect>()
        val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            host.container.sideEffectFlow.collect { effects += it }
        }
        lateinit var fixture: Fixture
        val controller = SessionDisplayController(host) { fixture.engine }
        fixture = Fixture(host, controller, effects, engine)
        try {
            assertions(fixture)
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun deniedSelectionKeepsConfirmedDisplayAndPickerAndReportsRecovery() = runTest {
        val engine = Engine { Result.failure(IllegalStateException("private endpoint detail")) }
        withController(engine = engine) { fixture ->
            fixture.controller.selectDisplay(7).join()
            runCurrent()
            assertEquals(listOf(7), engine.selections)
            assertEquals(initial, fixture.host.container.stateFlow.value)
            assertEquals(listOf(failure), fixture.effects)
        }
    }

    @Test
    fun missingEngineDoesNotClaimThatDisplayChanged() = runTest {
        withController(engine = null) { fixture ->
            fixture.controller.selectDisplay(7).join()
            runCurrent()
            assertEquals(initial, fixture.host.container.stateFlow.value)
            assertEquals(listOf(failure), fixture.effects)
        }
    }

    @Test
    fun successfulSelectionWaitsForAcceptanceThenClosesPicker() = runTest {
        val entered = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Result<Unit>>()
        val engine = Engine {
            entered.complete(Unit)
            reply.await()
        }
        withController(engine = engine) { fixture ->
            val pending = fixture.controller.selectDisplay(7)
            entered.await()
            assertEquals(initial, fixture.host.container.stateFlow.value)
            assertTrue(fixture.effects.isEmpty())
            reply.complete(Result.success(Unit))
            pending.join()
            runCurrent()
            assertEquals(listOf(7), engine.selections)
            assertEquals(
                initial.copy(
                    display = initial.display.copy(
                        selectedDisplayIndex = 7,
                        selectedDisplayName = "Studio",
                        displayPickerVisible = false,
                    ),
                ),
                fixture.host.container.stateFlow.value,
            )
            assertEquals(listOf(SessionSideEffect.ShowToast(uiText(Res.string.msg_showing, "Studio"))), fixture.effects)
        }
    }

    @Test
    fun invalidDisplayIdDoesNotCallEngineOrEmitFeedback() = runTest {
        val engine = Engine()
        withController(engine = engine) { fixture ->
            fixture.controller.selectDisplay(1).join()
            runCurrent()
            assertTrue(engine.selections.isEmpty())
            assertEquals(initial, fixture.host.container.stateFlow.value)
            assertTrue(fixture.effects.isEmpty())
        }
    }

    @Test
    fun failedCycleKeepsConfirmedDisplayAndExistingPicker() = runTest {
        val engine = Engine { Result.failure(IllegalStateException("host refused")) }
        withController(engine = engine) { fixture ->
            fixture.controller.cycleDisplay().join()
            runCurrent()
            assertEquals(listOf(7), engine.selections)
            assertEquals(initial, fixture.host.container.stateFlow.value)
            assertEquals(listOf(failure), fixture.effects)
        }
    }

    @Test
    fun successfulCycleUsesDisplayIdsAndWrapsBackToMain() = runTest {
        val engine = Engine()
        withController(
            state = initial.copy(
                display = initial.display.copy(
                    displayPickerVisible = false,
                ),
            ),
            engine = engine,
        ) { fixture ->
            fixture.controller.cycleDisplay().join()
            fixture.controller.cycleDisplay().join()
            runCurrent()
            assertEquals(listOf(7, 2), engine.selections)
            assertEquals(
                initial.copy(
                    display = initial.display.copy(
                        displayPickerVisible = false,
                    ),
                ),
                fixture.host.container.stateFlow.value,
            )
            assertEquals(
                listOf(
                    SessionSideEffect.ShowToast(uiText(Res.string.msg_showing, "Studio")),
                    SessionSideEffect.ShowToast(uiText(Res.string.msg_showing, "Main")),
                ),
                fixture.effects,
            )
        }
    }

    @Test
    fun cycleWithMoreThanTwoDisplaysOpensPickerWithoutSwitching() = runTest {
        val state = initial.copy(
            display = initial.display.copy(
                displays = displays + RemoteDisplay(index = 11, width = 1920, height = 1080, name = "Portrait"),
                displayPickerVisible = false,
            ),
        )
        val engine = Engine()
        withController(state, engine) { fixture ->
            fixture.controller.cycleDisplay().join()
            runCurrent()
            assertEquals(
                state.copy(
                    display = state.display.copy(
                        displayPickerVisible = true,
                    ),
                ),
                fixture.host.container.stateFlow.value,
            )
            assertTrue(engine.selections.isEmpty())
            assertTrue(fixture.effects.isEmpty())
        }
    }

    @Test
    fun cancellationInsideResultRetiresActualIntentWithoutSuccessOrFailure() = runTest {
        val cancelled = CancellationException("owner retired")
        var attempts = 0
        val engine = Engine {
            attempts++
            if (attempts == 1) Result.failure(cancelled) else Result.success(Unit)
        }
        withController(engine = engine) { fixture ->
            fixture.controller.selectDisplay(7).join()
            runCurrent()
            val execution = fixture.host.executions.single()
            assertTrue(execution.job.isCancelled)
            assertSame(cancelled, execution.completionCause)
            assertEquals(initial, fixture.host.container.stateFlow.value)
            assertTrue(fixture.effects.isEmpty())
            fixture.controller.selectDisplay(7).join()
            runCurrent()
            assertEquals(listOf(7, 7), engine.selections)
            assertFalse(fixture.host.executions.last().job.isCancelled)
            assertEquals(7, fixture.host.container.stateFlow.value.display.selectedDisplayIndex)
            assertEquals(listOf(SessionSideEffect.ShowToast(uiText(Res.string.msg_showing, "Studio"))), fixture.effects)
        }
    }

    @Test
    fun thrownCancellationRetiresActualIntentWithoutFeedback() = runTest {
        val cancelled = CancellationException("owner retired")
        withController(engine = Engine { throw cancelled }) { fixture ->
            fixture.controller.cycleDisplay().join()
            runCurrent()
            val execution = fixture.host.executions.single()
            assertTrue(execution.job.isCancelled)
            assertSame(cancelled, execution.completionCause)
            assertEquals(initial, fixture.host.container.stateFlow.value)
            assertTrue(fixture.effects.isEmpty())
        }
    }

    @Test
    fun lateSelectionCannotChangeReplacementHostOrAnnounceOldDisplay() = runTest {
        val entered = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Result<Unit>>()
        val oldEngine = Engine {
            entered.complete(Unit)
            reply.await()
        }
        withController(engine = oldEngine) { fixture ->
            val pending = fixture.controller.selectDisplay(7)
            entered.await()
            val next = initial.copy(
                connection = initial.connection.copy(
                    hostId = "studio",
                ),
                display = initial.display.copy(
                    selectedDisplayIndex = 2,
                    displayPickerVisible = false,
                ),
            )
            fixture.engine = Engine()
            fixture.host.replaceState(next).join()
            reply.complete(Result.success(Unit))
            pending.join()
            runCurrent()
            assertEquals(listOf(7), oldEngine.selections)
            assertEquals(next, fixture.host.container.stateFlow.value)
            assertTrue(fixture.effects.isEmpty())
        }
    }

    @Test
    fun lateSuccessFromDisconnectedEngineCannotChangeDisplayOrToast() = runTest {
        val entered = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Result<Unit>>()
        val engine = Engine {
            entered.complete(Unit)
            reply.await()
        }
        withController(engine = engine) { fixture ->
            val pending = fixture.controller.selectDisplay(7)
            entered.await()
            val disconnected = initial.copy(
                connection = initial.connection.copy(
                    connectionStatus = ConnectionStatus.DISCONNECTED,
                ),
            )
            engine.isConnected = false
            fixture.host.replaceState(disconnected).join()
            reply.complete(Result.success(Unit))
            pending.join()
            runCurrent()
            assertEquals(listOf(7), engine.selections)
            assertEquals(disconnected, fixture.host.container.stateFlow.value)
            assertTrue(fixture.effects.isEmpty())
        }
    }

    @Test
    fun lateFailureFromRetiredConnectionDoesNotToastInNewSession() = runTest {
        val entered = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Result<Unit>>()
        val engine = Engine {
            entered.complete(Unit)
            reply.await()
        }
        withController(engine = engine) { fixture ->
            val pending = fixture.controller.cycleDisplay()
            entered.await()
            engine.sessionGeneration++
            reply.complete(Result.failure(IllegalStateException("old connection rejected")))
            pending.join()
            runCurrent()
            assertEquals(initial, fixture.host.container.stateFlow.value)
            assertTrue(fixture.effects.isEmpty())
        }
    }

    @Test
    fun reorderedCatalogKeepsTheSameOutputInsteadOfItsOldSlot() = runTest {
        withController { fixture ->
            fixture.controller.onDisplays(listOf(displays[1].copy(index = 2), displays[0].copy(index = 7))).join()
            val display = fixture.host.container.stateFlow.value.display
            assertEquals(7, display.selectedDisplayIndex)
            assertEquals("Main", display.selectedDisplayName)
            assertTrue(fixture.engine!!.selections.isEmpty(), "A catalog update must never select another monitor on the host")
        }
    }

    @Test
    fun unplugAndIndexReuseStayUnavailableUntilTheOriginalOutputReturns() = runTest {
        withController { fixture ->
            fixture.controller.onDisplays(listOf(displays[1].copy(index = 2))).join()
            assertEquals(-1, fixture.host.container.stateFlow.value.display.selectedDisplayIndex)
            assertEquals("Main", fixture.host.container.stateFlow.value.display.selectedDisplayName)
            fixture.controller.onDisplays(listOf(displays[1].copy(index = 2), displays[0].copy(index = 11))).join()
            assertEquals(11, fixture.host.container.stateFlow.value.display.selectedDisplayIndex)
            assertEquals("Main", fixture.host.container.stateFlow.value.display.selectedDisplayName)
            assertTrue(fixture.engine!!.selections.isEmpty())
        }
    }

    @Test
    fun ambiguousOutputNamesNeverChooseTheFirstMatch() = runTest {
        withController { fixture ->
            fixture.controller.onDisplays(listOf(displays[0], displays[0].copy(index = 7))).join()
            assertEquals(-1, fixture.host.container.stateFlow.value.display.selectedDisplayIndex)
            assertEquals("Main", fixture.host.container.stateFlow.value.display.selectedDisplayName)
            assertTrue(fixture.engine!!.selections.isEmpty())
        }
    }

    @Test
    fun explicitSelectionCanReplaceAnUnavailableOutputAndThenFollowItsNewIndex() = runTest {
        withController { fixture ->
            fixture.controller.onDisplays(listOf(displays[1])).join()
            assertEquals(-1, fixture.host.container.stateFlow.value.display.selectedDisplayIndex)
            fixture.controller.selectDisplay(7).join()
            assertEquals("Studio", fixture.host.container.stateFlow.value.display.selectedDisplayName)
            fixture.controller.onDisplays(listOf(displays[1].copy(index = 11))).join()
            assertEquals(11, fixture.host.container.stateFlow.value.display.selectedDisplayIndex)
            assertEquals(listOf(7), fixture.engine!!.selections)
        }
    }

    @Test
    fun cyclingAnUnavailableSelectionOpensThePickerEvenWithOneRemainingOutput() = runTest {
        withController(state = initial.copy(display = initial.display.copy(displayPickerVisible = false))) { fixture ->
            fixture.controller.onDisplays(listOf(displays[1])).join()
            fixture.controller.cycleDisplay().join()
            assertTrue(fixture.host.container.stateFlow.value.display.displayPickerVisible)
            assertEquals(-1, fixture.host.container.stateFlow.value.display.selectedDisplayIndex)
            assertTrue(fixture.engine!!.selections.isEmpty(), "Opening recovery is not consent to select a replacement")
        }
    }

    @Test
    fun catalogRetiredBetweenIntentAdmissionAndReductionCannotPublish() = runTest {
        withController { fixture ->
            var ownershipReads = 0
            fixture.controller.onDisplays(listOf(displays[1])) { ++ownershipReads == 1 }.join()
            assertEquals(2, ownershipReads, "Publication rechecks the same owner inside the reducer")
            assertEquals(initial, fixture.host.container.stateFlow.value)
            assertTrue(fixture.engine!!.selections.isEmpty())
        }
    }
}
