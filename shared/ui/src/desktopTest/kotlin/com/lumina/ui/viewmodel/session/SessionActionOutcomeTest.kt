package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.security.PermissionActions
import com.lumina.domain.security.SessionPermissions
import com.lumina.eventlog.InteractionLogger
import com.lumina.eventlog.JsonlEventLogWriter
import com.lumina.plugins.DefaultPluginEventBus
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_couldn_t_change_scroll_direction_try
import com.lumina.ui.res.msg_couldn_t_close_tunnel_try_again
import com.lumina.ui.res.msg_couldn_t_load_tunnels_try_again
import com.lumina.ui.res.msg_couldn_t_open_tunnel_check_the
import com.lumina.ui.res.msg_couldn_t_switch_sides_try_again
import com.lumina.ui.res.msg_drawing_could_not_be_shared_try
import com.lumina.ui.res.msg_message_could_not_be_sent_try
import com.lumina.ui.res.msg_session_transfer_not_supported
import com.lumina.ui.res.msg_switch_sides_not_supported
import com.lumina.ui.text.uiText
import com.lumina.ui.viewmodel.SessionConnectionState
import com.lumina.ui.viewmodel.SessionInputState
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionToolsState
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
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

@OptIn(ExperimentalCoroutinesApi::class)
class SessionActionOutcomeTest {
    private class Host(scope: CoroutineScope, initialState: SessionUiState) : ContainerHost<SessionUiState, SessionSideEffect> {
        override val container: Container<SessionUiState, SessionSideEffect> = scope.container(initialState)
        val executions = mutableListOf<IntentExecution>()

        // Orbit 12 completes its returned tracking Job regardless of the intent's
        // outcome. Observe the real execution through the public host interface;
        // preserve the original transformer and the actual default container path.
        override fun intent(registerIdling: Boolean, transformer: suspend Syntax<SessionUiState, SessionSideEffect>.() -> Unit): Job =
            super.intent(registerIdling) {
                val execution = IntentExecution(requireNotNull(currentCoroutineContext()[Job]))
                executions += execution
                execution.job.invokeOnCompletion { execution.completionCause = it }
                transformer()
            }
    }

    private data class IntentExecution(val job: Job, var completionCause: Throwable? = null)

    @Test
    fun failedChatSendKeepsTheConversationUnchanged() = runTest {
        val host = Host(
            backgroundScope,
            SessionUiState(
                connection = SessionConnectionState(
                    connectionStatus = ConnectionStatus.CONNECTED,
                ),
            ),
        )
        val engine = SessionFeatureTestEngine().apply { chat = { throw IllegalStateException("transport failed") } }
        val controller = SessionChatController(host) { engine }

        assertFalse(controller.sendChatMessage("  hello  "))
        assertTrue(host.container.stateFlow.value.tools.chatMessages.isEmpty())
        assertEquals(
            SessionSideEffect.ShowToast(uiText(Res.string.msg_message_could_not_be_sent_try)),
            host.container.sideEffectFlow.first(),
        )
    }

    @Test
    fun successfulChatSendAddsOnlyTheAcceptedMessage() = runTest {
        val host = Host(
            backgroundScope,
            SessionUiState(
                connection = SessionConnectionState(
                    connectionStatus = ConnectionStatus.CONNECTED,
                ),
            ),
        )
        val accepted = mutableListOf<String>()
        val engine = SessionFeatureTestEngine().apply {
            chat = {
                accepted.add(it)
                Unit
            }
        }
        val controller = SessionChatController(host) { engine }

        assertTrue(controller.sendChatMessage("  hello  "))
        assertEquals(listOf("hello"), accepted)
        assertEquals(listOf("hello"), host.container.stateFlow.value.tools.chatMessages.map { it.text })
    }

    @Test
    fun failedTunnelActionsKeepTheLastKnownList() = runTest {
        val host = Host(
            backgroundScope,
            SessionUiState(
                connection = SessionConnectionState(
                    connectionStatus = ConnectionStatus.CONNECTED,
                ),
                input = SessionInputState(
                    permissions = SessionPermissions(canTunnel = true),
                ),
                tools = SessionToolsState(
                    tunnels = listOf("existing"),
                ),
            ),
        )
        val engine = SessionFeatureTestEngine().apply {
            listTunnels = { throw IllegalStateException("list failed") }
            openTunnel = { throw IllegalStateException("open failed") }
            closeTunnel = { throw IllegalStateException("close failed") }
        }
        val controller = SessionTunnelController(host) { engine }

        controller.refreshTunnels().join()
        controller.openTunnel(8080).join()
        controller.closeTunnel("existing").join()
        runCurrent()

        assertEquals(listOf("existing"), host.container.stateFlow.value.tools.tunnels)
        assertEquals(
            listOf(
                uiText(Res.string.msg_couldn_t_load_tunnels_try_again),
                uiText(Res.string.msg_couldn_t_open_tunnel_check_the),
                uiText(Res.string.msg_couldn_t_close_tunnel_try_again),
            ),
            List(3) { (host.container.sideEffectFlow.first() as SessionSideEffect.ShowToast).message },
        )
    }

    @Test
    fun successfulTunnelOpenRefreshesTheVisibleList() = runTest {
        val host = Host(
            backgroundScope,
            SessionUiState(
                connection = SessionConnectionState(
                    connectionStatus = ConnectionStatus.CONNECTED,
                ),
                input = SessionInputState(
                    permissions = SessionPermissions(canTunnel = true),
                ),
            ),
        )
        var openedPort: Int? = null
        val engine = SessionFeatureTestEngine().apply {
            listTunnels = { listOf("new-tunnel") }
            openTunnel = {
                openedPort = it
                "new-tunnel"
            }
        }
        val controller = SessionTunnelController(host) { engine }

        controller.openTunnel(8080).join()
        runCurrent()

        assertEquals(8080, openedPort)
        assertEquals(listOf("new-tunnel"), host.container.stateFlow.value.tools.tunnels)
    }

    @Test fun disabledLocalChatAndTunnelPermissionsNeverReachTheSession() = runTest {
        val initial = SessionUiState(
            connection = SessionConnectionState(
                connectionStatus = ConnectionStatus.CONNECTED,
            ),
            input = SessionInputState(
                permissions = SessionPermissions(canChat = false, canTunnel = false),
            ),
        )
        val host = Host(backgroundScope, initial)
        var calls = 0
        val engine = SessionFeatureTestEngine().apply {
            chat = { calls++ }
            listTunnels = {
                calls++
                emptyList()
            }
            openTunnel = {
                calls++
                "denied"
            }
            closeTunnel = { calls++ }
        }
        val chat = SessionChatController(host) { engine }
        val tunnels = SessionTunnelController(host) { engine }
        chat.toggleChat().join()
        assertFalse(chat.sendChatMessage("private"))
        tunnels.toggleTunnelSheet().join()
        tunnels.refreshTunnels().join()
        tunnels.openTunnel(8080).join()
        tunnels.closeTunnel("denied").join()
        assertEquals(0, calls)
        assertEquals(initial, host.container.stateFlow.value)
    }

    @Test fun sessionGrantsAllowChatAndTunnelActionsWithoutChangingTheBaseProfile() = runTest {
        val permissions = SessionPermissions(canChat = false, canTunnel = false)
            .withGrant(PermissionActions.CHAT, true).withGrant(PermissionActions.TUNNEL, true)
        val host = Host(
            backgroundScope,
            SessionUiState(
                connection = SessionConnectionState(
                    connectionStatus = ConnectionStatus.CONNECTED,
                ),
                input = SessionInputState(
                    permissions = permissions,
                ),
            ),
        )
        val messages = mutableListOf<String>()
        val ports = mutableListOf<Int>()
        val engine = SessionFeatureTestEngine().apply {
            chat = {
                messages.add(it)
                Unit
            }
            openTunnel = {
                ports += it
                "granted"
            }
            listTunnels = { listOf("granted") }
        }
        assertTrue(SessionChatController(host) { engine }.sendChatMessage("allowed"))
        SessionTunnelController(host) { engine }.openTunnel(8080).join()
        assertEquals(listOf("allowed"), messages)
        assertEquals(listOf(8080), ports)
        assertEquals(listOf("granted"), host.container.stateFlow.value.tools.tunnels)
        assertFalse(host.container.stateFlow.value.input.permissions.canTunnel)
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
            assertEquals(listOf(SessionSideEffect.ShowToast(uiText(Res.string.msg_drawing_could_not_be_shared_try))), effects)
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
    fun unknownPeerCannotSendSwitchSidesOrClaimASessionTransferWasRequested() = runTest {
        var sends = 0
        withNativeFeatures(
            peerActionsSupported = false,
            requestSwitchSides = { sends++ },
            transferSession = { sends++ },
        ) { host, controller, effects ->
            val before = host.container.stateFlow.value
            controller.switchSides().join()
            controller.transferSession("tablet", null).join()
            runCurrent()
            assertEquals(0, sends)
            assertEquals(before, host.container.stateFlow.value)
            assertEquals(
                listOf(
                    SessionSideEffect.ShowToast(uiText(Res.string.msg_switch_sides_not_supported)),
                    SessionSideEffect.ShowToast(uiText(Res.string.msg_session_transfer_not_supported)),
                ),
                effects,
            )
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
            assertEquals(listOf(SessionSideEffect.ShowToast(uiText(Res.string.msg_couldn_t_switch_sides_try_again))), effects)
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
            assertFalse(host.container.stateFlow.value.input.reverseScroll, "The pending request must not change the visible setting")
            decision.complete(Unit)
            pending.join()
            assertTrue(host.container.stateFlow.value.input.reverseScroll)
            controller.toggleReverseScroll().join()
            runCurrent()
            assertEquals(listOf(true, false), requests)
            assertFalse(host.container.stateFlow.value.input.reverseScroll)
            assertTrue(effects.isEmpty())
        }
    }

    @Test
    fun nativeReverseScrollDenialKeepsLastAcceptedValueAndAllowsTheNextRequest() = runTest {
        val initial = SessionUiState(
            connection = SessionConnectionState(
                connectionStatus = ConnectionStatus.CONNECTED,
            ),
            input = SessionInputState(
                reverseScroll = true,
            ),
        )
        val requests = mutableListOf<Boolean>()
        withNativeFeatures(initial, setReverseScroll = { enabled ->
            requests += enabled
            if (requests.size == 1) throw IllegalStateException("host denied scroll setting")
        }) { host, controller, effects ->
            controller.toggleReverseScroll().join()
            runCurrent()
            assertEquals(initial, host.container.stateFlow.value)
            assertEquals(listOf(false), requests)
            assertEquals(listOf(SessionSideEffect.ShowToast(uiText(Res.string.msg_couldn_t_change_scroll_direction_try))), effects)
            controller.toggleReverseScroll().join()
            runCurrent()
            assertEquals(listOf(false, false), requests)
            assertEquals(
                initial.copy(
                    input = initial.input.copy(
                        reverseScroll = false,
                    ),
                ),
                host.container.stateFlow.value,
            )
            assertEquals(1, effects.size, "A successful retry must not replay the earlier failure")
        }
    }

    @Test
    fun nativeReverseScrollCancellationRetiresTheIntentAndKeepsTheAcceptedValue() = runTest {
        val initial = SessionUiState(
            connection = SessionConnectionState(
                connectionStatus = ConnectionStatus.CONNECTED,
            ),
            input = SessionInputState(
                reverseScroll = true,
            ),
        )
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
            assertEquals(
                initial.copy(
                    input = initial.input.copy(
                        reverseScroll = false,
                    ),
                ),
                host.container.stateFlow.value,
            )
            assertTrue(effects.isEmpty())
        }
    }

    private suspend fun TestScope.withNativeFeatures(
        initial: SessionUiState = SessionUiState(
            connection = SessionConnectionState(
                connectionStatus = ConnectionStatus.CONNECTED,
            ),
        ),
        sendWhiteboard: (String) -> Unit = {},
        requestSwitchSides: () -> Unit = {},
        transferSession: () -> Unit = {},
        peerActionsSupported: Boolean = true,
        setReverseScroll: suspend (Boolean) -> Unit = {},
        assertions: suspend (Host, SessionFeatureController, List<SessionSideEffect>) -> Unit,
    ) {
        assertFalse(initial.connection.browserScreenViewOnly, "This fixture must exercise the non-browser controller path")
        val host = Host(backgroundScope, initial)
        val effects = mutableListOf<SessionSideEffect>()
        val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            host.container.sideEffectFlow.collect { effects += it }
        }
        val log = Files.createTempFile("native-feature-outcomes", ".jsonl")
        val media = SessionMediaServices()
        val ownedEngine = SessionFeatureTestEngine().apply {
            supportsSwitchSides = peerActionsSupported
            supportsSessionTransfer = peerActionsSupported
            whiteboard = { sendWhiteboard(it) }
            switchSides = { requestSwitchSides() }
            transfer = { _, _, _, _ -> transferSession() }
            reverseScroll = setReverseScroll
        }
        try {
            val controller = SessionFeatureController(
                host = host,
                sessionMedia = media,
                interactionLogger = InteractionLogger(
                    JsonlEventLogWriter(log.toString()),
                    FakeConfigRepository(LuminaConfig()),
                    DefaultPluginEventBus(),
                    backgroundScope,
                ),
                engineProvider = {
                    ownedEngine
                },
            )
            assertions(host, controller, effects)
        } finally {
            collector.cancel()
            media.close()
            Files.deleteIfExists(log)
        }
    }
}
