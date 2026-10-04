package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.LuminaConfig
import com.lumina.engine.rust.RustEngineBridge
import com.lumina.eventlog.InteractionLogger
import com.lumina.eventlog.JsonlEventLogWriter
import com.lumina.plugins.DefaultPluginEventBus
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.orbitmvi.orbit.Container
import org.orbitmvi.orbit.ContainerHost
import org.orbitmvi.orbit.container
import org.orbitmvi.orbit.syntax.Syntax
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SessionActionOutcomeTest {
    private class Host(scope: CoroutineScope, initialState: SessionUiState) : ContainerHost<SessionUiState, SessionSideEffect> {
        override val container: Container<SessionUiState, SessionSideEffect> = scope.container(initialState)
        val executions = mutableListOf<IntentExecution>()

        // Orbit 12 completes its returned tracking Job regardless of the intent's
        // outcome. Observe the real execution through the public host interface;
        // preserve the original transformer and the actual default container path.
        override fun intent(
            registerIdling: Boolean,
            transformer: suspend Syntax<SessionUiState, SessionSideEffect>.() -> Unit,
        ): Job = super.intent(registerIdling) {
            val execution = IntentExecution(requireNotNull(currentCoroutineContext()[Job]))
            executions += execution
            execution.job.invokeOnCompletion { execution.completionCause = it }
            transformer()
        }
    }

    private data class IntentExecution(val job: Job, var completionCause: Throwable? = null)

    @Test
    fun failedChatSendKeepsTheConversationUnchanged() = runTest {
        val host = Host(backgroundScope, SessionUiState(connectionStatus = ConnectionStatus.CONNECTED))
        val controller = SessionChatController(host, backgroundScope, RustEngineBridge()) {
            throw IllegalStateException("transport failed")
        }

        assertFalse(controller.sendChatMessage("  hello  "))
        assertTrue(host.container.stateFlow.value.chatMessages.isEmpty())
        assertEquals(
            SessionSideEffect.ShowToast("Message could not be sent. Try again."),
            host.container.sideEffectFlow.first(),
        )
    }

    @Test
    fun successfulChatSendAddsOnlyTheAcceptedMessage() = runTest {
        val host = Host(backgroundScope, SessionUiState(connectionStatus = ConnectionStatus.CONNECTED))
        val accepted = mutableListOf<String>()
        val controller = SessionChatController(host, backgroundScope, RustEngineBridge(), accepted::add)

        assertTrue(controller.sendChatMessage("  hello  "))
        assertEquals(listOf("hello"), accepted)
        assertEquals(listOf("hello"), host.container.stateFlow.value.chatMessages.map { it.text })
    }

    @Test
    fun failedTunnelActionsKeepTheLastKnownList() = runTest {
        val host = Host(
            backgroundScope,
            SessionUiState(connectionStatus = ConnectionStatus.CONNECTED, tunnels = listOf("existing")),
        )
        val controller = SessionTunnelController(
            host = host,
            scope = backgroundScope,
            rustBridge = RustEngineBridge(),
            listTunnels = { throw IllegalStateException("list failed") },
            openTunnelOnHost = { throw IllegalStateException("open failed") },
            closeTunnelOnHost = { throw IllegalStateException("close failed") },
        )

        controller.refreshTunnels().join()
        controller.openTunnel(8080).join()
        controller.closeTunnel("existing").join()
        runCurrent()

        assertEquals(listOf("existing"), host.container.stateFlow.value.tunnels)
        assertEquals(
            listOf(
                "Couldn’t load tunnels. Try again.",
                "Couldn’t open tunnel. Check the port and try again.",
                "Couldn’t close tunnel. Try again.",
            ),
            List(3) { (host.container.sideEffectFlow.first() as SessionSideEffect.ShowToast).message },
        )
    }

    @Test
    fun successfulTunnelOpenRefreshesTheVisibleList() = runTest {
        val host = Host(backgroundScope, SessionUiState(connectionStatus = ConnectionStatus.CONNECTED))
        var openedPort: Int? = null
        val controller = SessionTunnelController(
            host = host,
            scope = backgroundScope,
            rustBridge = RustEngineBridge(),
            listTunnels = { listOf("new-tunnel") },
            openTunnelOnHost = {
                openedPort = it
                "new-tunnel"
            },
        )

        controller.openTunnel(8080).join()
        runCurrent()

        assertEquals(8080, openedPort)
        assertEquals(listOf("new-tunnel"), host.container.stateFlow.value.tunnels)
    }

    // Real Orbit feature-controller admission with injected host adapters. These
    // tests do not claim a native network connection, media, or host execution.
    @Test
    fun nativeWhiteboardSuccessForwardsOnceWithoutClaimingAStateChange() = runTest {
        val payload = "[{\"x\":0.25,\"y\":0.5}]"
        val sent = mutableListOf<String>()
        withNativeFeatures(sendWhiteboard = sent::add) { host, controller, effects ->
            val before = host.container.stateFlow.value
            controller.sendWhiteboard(payload).join()
            runCurrent()
            assertEquals(listOf(payload), sent)
            assertEquals(before, host.container.stateFlow.value)
            assertTrue(effects.isEmpty())
        }
    }

    @Test
    fun nativeWhiteboardFailureShowsRecoveryAndKeepsSessionState() = runTest {
        var attempts = 0
        withNativeFeatures(sendWhiteboard = {
            attempts++
            throw IllegalStateException("host refused drawing")
        }) { host, controller, effects ->
            val before = host.container.stateFlow.value
            controller.sendWhiteboard("fixture drawing").join()
            runCurrent()
            assertEquals(1, attempts)
            assertEquals(before, host.container.stateFlow.value)
            assertEquals(listOf(SessionSideEffect.ShowToast("Drawing could not be shared. Try again.")), effects)
        }
    }

    @Test
    fun nativeWhiteboardCancellationRetiresTheIntentWithoutAFailureToast() = runTest {
        var attempts = 0
        val cancellation = CancellationException("owner retired")
        withNativeFeatures(sendWhiteboard = {
            attempts++
            if (attempts == 1) throw cancellation
        }) { host, controller, effects ->
            val before = host.container.stateFlow.value
            val job = controller.sendWhiteboard("fixture drawing")
            job.join()
            runCurrent()
            assertEquals(1, attempts)
            val execution = host.executions.single()
            assertTrue(execution.job.isCancelled, "The actual intent execution must preserve cancellation")
            assertSame(cancellation, execution.completionCause, "The original cancellation must escape the controller unchanged")
            assertEquals(before, host.container.stateFlow.value)
            assertTrue(effects.isEmpty())
            controller.sendWhiteboard("next fixture drawing").join()
            runCurrent()
            assertEquals(2, attempts, "Canceling one request must not poison the next intent")
            assertFalse(host.executions.last().job.isCancelled)
            assertEquals(before, host.container.stateFlow.value)
            assertTrue(effects.isEmpty())
        }
    }

    @Test
    fun nativeSwitchSidesSuccessRequestsOnceWithoutClaimingTransferCompleted() = runTest {
        var attempts = 0
        withNativeFeatures(requestSwitchSides = { attempts++ }) { host, controller, effects ->
            val before = host.container.stateFlow.value
            controller.switchSides().join()
            runCurrent()
            assertEquals(1, attempts)
            assertEquals(before, host.container.stateFlow.value)
            assertTrue(effects.isEmpty(), "Submitting a request is not confirmation that sides switched")
        }
    }

    @Test
    fun nativeSwitchSidesFailureShowsRecoveryAndKeepsSessionState() = runTest {
        var attempts = 0
        withNativeFeatures(requestSwitchSides = {
            attempts++
            throw IllegalStateException("host denied transfer")
        }) { host, controller, effects ->
            val before = host.container.stateFlow.value
            controller.switchSides().join()
            runCurrent()
            assertEquals(1, attempts)
            assertEquals(before, host.container.stateFlow.value)
            assertEquals(listOf(SessionSideEffect.ShowToast("Couldn’t switch sides. Try again.")), effects)
        }
    }

    @Test
    fun nativeSwitchSidesCancellationRetiresTheIntentWithoutAFailureToast() = runTest {
        var attempts = 0
        val cancellation = CancellationException("owner retired")
        withNativeFeatures(requestSwitchSides = {
            attempts++
            if (attempts == 1) throw cancellation
        }) { host, controller, effects ->
            val before = host.container.stateFlow.value
            val job = controller.switchSides()
            job.join()
            runCurrent()
            assertEquals(1, attempts)
            val execution = host.executions.single()
            assertTrue(execution.job.isCancelled, "The actual intent execution must preserve cancellation")
            assertSame(cancellation, execution.completionCause, "The original cancellation must escape the controller unchanged")
            assertEquals(before, host.container.stateFlow.value)
            assertTrue(effects.isEmpty())
            controller.switchSides().join()
            runCurrent()
            assertEquals(2, attempts, "Canceling one request must not poison the next intent")
            assertFalse(host.executions.last().job.isCancelled)
            assertEquals(before, host.container.stateFlow.value)
            assertTrue(effects.isEmpty())
        }
    }

    @Test
    fun nativeReverseScrollChangesOnlyAfterHostAcceptanceAndCanBeRestored() = runTest {
        val entered = CompletableDeferred<Unit>()
        val decision = CompletableDeferred<Unit>()
        val requests = mutableListOf<Boolean>()
        withNativeFeatures(setReverseScroll = { enabled ->
            requests += enabled
            entered.complete(Unit)
            decision.await()
        }) { host, controller, effects ->
            val pending = controller.toggleReverseScroll()
            entered.await()
            assertEquals(listOf(true), requests)
            assertFalse(host.container.stateFlow.value.reverseScroll, "The pending request must not change the visible setting")
            decision.complete(Unit)
            pending.join()
            assertTrue(host.container.stateFlow.value.reverseScroll)
            controller.toggleReverseScroll().join()
            runCurrent()
            assertEquals(listOf(true, false), requests)
            assertFalse(host.container.stateFlow.value.reverseScroll)
            assertTrue(effects.isEmpty())
        }
    }

    @Test
    fun nativeReverseScrollDenialKeepsLastAcceptedValueAndAllowsTheNextRequest() = runTest {
        val initial = SessionUiState(connectionStatus = ConnectionStatus.CONNECTED, reverseScroll = true)
        val requests = mutableListOf<Boolean>()
        withNativeFeatures(initial, setReverseScroll = { enabled ->
            requests += enabled
            if (requests.size == 1) throw IllegalStateException("host denied scroll setting")
        }) { host, controller, effects ->
            controller.toggleReverseScroll().join()
            runCurrent()
            assertEquals(initial, host.container.stateFlow.value)
            assertEquals(listOf(false), requests)
            assertEquals(listOf(SessionSideEffect.ShowToast("Couldn’t change scroll direction. Try again.")), effects)
            controller.toggleReverseScroll().join()
            runCurrent()
            assertEquals(listOf(false, false), requests)
            assertEquals(initial.copy(reverseScroll = false), host.container.stateFlow.value)
            assertEquals(1, effects.size, "A successful retry must not replay the earlier failure")
        }
    }

    @Test
    fun nativeReverseScrollCancellationRetiresTheIntentAndKeepsTheAcceptedValue() = runTest {
        val initial = SessionUiState(connectionStatus = ConnectionStatus.CONNECTED, reverseScroll = true)
        val requests = mutableListOf<Boolean>()
        val cancellation = CancellationException("owner retired")
        withNativeFeatures(initial, setReverseScroll = { enabled ->
            requests += enabled
            if (requests.size == 1) throw cancellation
        }) { host, controller, effects ->
            val job = controller.toggleReverseScroll()
            job.join()
            runCurrent()
            assertEquals(listOf(false), requests)
            val execution = host.executions.single()
            assertTrue(execution.job.isCancelled, "The actual intent execution must preserve cancellation")
            assertSame(cancellation, execution.completionCause, "The original cancellation must escape the controller unchanged")
            assertEquals(initial, host.container.stateFlow.value)
            assertTrue(effects.isEmpty())
            controller.toggleReverseScroll().join()
            runCurrent()
            assertEquals(listOf(false, false), requests)
            assertFalse(host.executions.last().job.isCancelled, "Canceling one request must not poison the next intent")
            assertEquals(initial.copy(reverseScroll = false), host.container.stateFlow.value)
            assertTrue(effects.isEmpty())
        }
    }

    private suspend fun TestScope.withNativeFeatures(
        initial: SessionUiState = SessionUiState(connectionStatus = ConnectionStatus.CONNECTED),
        sendWhiteboard: (String) -> Unit = {},
        requestSwitchSides: () -> Unit = {},
        setReverseScroll: suspend (Boolean) -> Unit = {},
        assertions: suspend (Host, SessionFeatureController, List<SessionSideEffect>) -> Unit,
    ) {
        assertFalse(initial.browserScreenViewOnly, "This fixture must exercise the non-browser controller path")
        val host = Host(backgroundScope, initial)
        val effects = mutableListOf<SessionSideEffect>()
        val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            host.container.sideEffectFlow.collect { effects += it }
        }
        val log = Files.createTempFile("native-feature-outcomes", ".jsonl")
        val media = SessionMediaServices()
        try {
            val controller = SessionFeatureController(
                host = host,
                scope = backgroundScope,
                sessionMedia = media,
                interactionLogger = InteractionLogger(
                    JsonlEventLogWriter(log.toString()),
                    FakeConfigRepository(LuminaConfig()),
                    DefaultPluginEventBus(),
                    backgroundScope,
                ),
                rustBridge = RustEngineBridge(),
                engineProvider = { null },
                sendWhiteboardToHost = sendWhiteboard,
                requestSwitchSidesOnHost = requestSwitchSides,
                setReverseScrollOnHost = setReverseScroll,
            )
            assertions(host, controller, effects)
        } finally {
            collector.cancel()
            media.close()
            Files.deleteIfExists(log)
        }
    }
}
