package com.lumina.ui.viewmodel

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.lumina.connectivity.ConnectionState
import com.lumina.connectivity.ConnectivityManager
import com.lumina.connectivity.P2PSession
import com.lumina.connectivity.RelaySession
import com.lumina.connectivity.usecase.ConnectToHostUseCase
import com.lumina.connectivity.vnc.VncMachineStore
import com.lumina.domain.connectivity.HostEndpointResolver
import com.lumina.domain.db.LuminaDatabase
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.ConnectivityPath
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.RemoteHost
import com.lumina.domain.model.ResolvedEndpoint
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.TransportType
import com.lumina.domain.model.VncAuthMode
import com.lumina.domain.repository.MachineLifecycleRepository
import com.lumina.domain.repository.SessionRepository
import com.lumina.domain.security.CredentialVault
import com.lumina.domain.usecase.NegotiateCapabilitiesUseCase
import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.COMPANION_MAX_TEXT_BYTES
import com.lumina.engine.protocol.ClipboardPayload
import com.lumina.engine.protocol.DeniedProtocolOperation
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.FileTransferHandle
import com.lumina.engine.protocol.FileTransferRequest
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.ProtocolEngineFactory
import com.lumina.engine.protocol.UnavailableProtocolOperation
import com.lumina.engine.protocol.UnsupportedProtocolOperation
import com.lumina.engine.protocol.VideoFrame
import com.lumina.engine.rust.RustEngineBridge
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.eventlog.InteractionLogger
import com.lumina.eventlog.JsonlEventLogWriter
import com.lumina.plugins.BuiltinPluginLoader
import com.lumina.plugins.DefaultPluginEventBus
import com.lumina.plugins.DefaultPluginRegistry
import com.lumina.plugins.LuminaPlugin
import com.lumina.plugins.PluginLoader
import com.lumina.plugins.PluginMetadata
import com.lumina.plugins.SessionPluginCoordinator
import com.lumina.ui.components.session.sessionControlCapabilities
import com.lumina.ui.preview.HostPreviewStore
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_delivery_history_is_full_clear_or
import com.lumina.ui.res.msg_input_couldn_t_reach_the_computer
import com.lumina.ui.res.msg_input_outcome_uncertain
import com.lumina.ui.res.msg_text_is_too_long_for_the
import com.lumina.ui.res.msg_text_is_too_long_to_type
import com.lumina.ui.res.msg_the_connection_changed_while_this_text_2
import com.lumina.ui.res.msg_the_destination_changed_is_focused_now
import com.lumina.ui.res.msg_the_original_window_can_t_be
import com.lumina.ui.text.UiText
import com.lumina.ui.text.assertText
import com.lumina.ui.text.describe
import com.lumina.ui.text.isText
import com.lumina.ui.text.verbatim
import com.lumina.ui.viewmodel.session.FakeConfigRepository
import com.lumina.ui.viewmodel.session.LITERAL_MAX_TEXT_BYTES
import com.lumina.ui.viewmodel.session.MAX_TEXT_SUBMISSIONS_PER_TARGET
import com.lumina.ui.viewmodel.session.NoOpHostRepository
import com.lumina.ui.viewmodel.session.SESSION_INPUT_REFERENCE_HEIGHT
import com.lumina.ui.viewmodel.session.SESSION_INPUT_REFERENCE_WIDTH
import com.lumina.ui.viewmodel.session.SessionConnectCoordinator
import com.lumina.ui.viewmodel.session.SessionInputActions
import com.lumina.ui.viewmodel.session.SessionMediaServices
import com.lumina.ui.viewmodel.session.SessionRemoteIo
import com.lumina.ui.viewmodel.session.SessionTextDeliveryState
import com.lumina.ui.viewmodel.session.SessionTextRoute
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Honest literal-input dispatch through the real [SessionViewModel] (real Orbit
 * container, real session-owned dispatcher): a batch the transport cannot
 * deliver surfaces as an explicit failure — ONE updatable consolidated
 * interruption state for raw input, a FAILED text record for submissions —
 * never a quiet success, and a delivered batch arrives mapped through the
 * session's reference frame. Text submissions are reserved atomically inside
 * one serialized intent: racing callers cannot steal each other's slot, a
 * stale destination is refused before anything is sent, and a companion-bound
 * retry refuses instead of silently retargeting.
 */
class SessionLiteralDispatchTest {
    private val vncHost = "vnc://box.local:5900"
    private val vncProfile = ConnectionProfile(
        id = "vnc_box",
        name = "Box",
        hostId = "vnc://box.local:5900",
        vncAuthMode = VncAuthMode.NONE,
    )

    /**
     * Engine stand-in that records wire input; [inputError] fails every send.
     * The companion fields emulate a live companion transport: a non-null
     * [companionSnapshot] makes refreshes succeed (and routes text submissions
     * through `paste_text`), and [correlatedResult] stands in for the host's
     * correlated response.
     */
    private class RecordingInputEngine : ProtocolEngine {
        val sent = mutableListOf<InputEvent>()
        var inputError: Throwable? = null

        /** Fails every send once this many events already went out (mid-batch stop). */
        var failFromSentCount: Int? = null

        /** Parks every input send until completed; models a stalled native transport. */
        var sendGate: CompletableDeferred<Unit>? = null

        /** Sends that entered the transport (parked or completed). */
        val sendAttempts = AtomicInteger()

        /** Completed [disconnect] calls — proof that teardown ran without waiting. */
        val disconnectCount = AtomicInteger()

        /** Completed correlated `paste_text` invocations. */
        val correlatedCalls = AtomicInteger()

        /** Parks every correlated paste until completed; models a slow host response. */
        var correlatedGate: CompletableDeferred<Unit>? = null

        var companionSnapshot: com.lumina.engine.protocol.DesktopCompanionSnapshot? = null
        var correlatedResult: Result<com.lumina.engine.protocol.DesktopCompanionActionResult>? = null
        val desktopActions = mutableListOf<DesktopCompanionAction>()
        var desktopActionResult: Result<com.lumina.engine.protocol.DesktopCompanionSnapshot>? = null

        override val transport: TransportType = TransportType.VNC
        override val isConnected: Boolean = true

        override suspend fun connect(session: NegotiatedSession): Result<Unit> = Result.success(Unit)
        val frames = MutableStateFlow<VideoFrame?>(null)
        override fun observeVideoFrames(): Flow<VideoFrame> = frames.filterNotNull()
        override fun observeMetrics(): Flow<StreamMetrics> = emptyFlow()
        override suspend fun sendInputEvent(event: InputEvent): Result<Unit> {
            sendAttempts.incrementAndGet()
            sendGate?.await()
            inputError?.let { return Result.failure(it) }
            failFromSentCount?.let { if (sent.size >= it) return Result.failure(IllegalStateException("broken pipe")) }
            sent += event
            return Result.success(Unit)
        }

        override suspend fun disconnect(): Result<Unit> {
            disconnectCount.incrementAndGet()
            return Result.success(Unit)
        }

        override suspend fun fetchDesktopCompanion(): Result<com.lumina.engine.protocol.DesktopCompanionSnapshot> =
            companionSnapshot?.let { Result.success(it) }
                ?: Result.failure(UnsupportedProtocolOperation("Desktop companion is unavailable for this transport"))

        override suspend fun invokeDesktopActionCorrelated(
            action: com.lumina.engine.protocol.DesktopCompanionAction,
        ): Result<com.lumina.engine.protocol.DesktopCompanionActionResult> {
            correlatedCalls.incrementAndGet()
            correlatedGate?.await()
            return correlatedResult
                ?: Result.failure(UnsupportedProtocolOperation("Desktop companion is unavailable for this transport"))
        }

        override suspend fun invokeDesktopAction(
            action: DesktopCompanionAction,
        ): Result<com.lumina.engine.protocol.DesktopCompanionSnapshot> {
            desktopActions += action
            return desktopActionResult ?: fetchDesktopCompanion()
        }

        override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> = Result.success(Unit)
        override suspend fun requestFileTransfer(request: FileTransferRequest): Result<FileTransferHandle> =
            Result.success(FileTransferHandle(id = "test", totalBytes = 0))

        override suspend fun startAudio(): Result<Unit> = Result.success(Unit)
        override suspend fun stopAudio(): Result<Unit> = Result.success(Unit)
        override suspend fun sendAudioFrame(frame: AudioFrame): Result<Unit> = Result.success(Unit)
    }

    private class Harness(
        val vm: SessionViewModel,
        val vault: CredentialVault,
        val engine: RecordingInputEngine,
        val effects: ConcurrentLinkedQueue<SessionSideEffect>,
        private val collectors: CoroutineScope,
        private val vmScope: CoroutineScope,
        private val scheduler: TestCoroutineScheduler,
    ) {
        fun sideEffects(): List<SessionSideEffect> = effects.toList()

        suspend fun awaitFinalState(timeoutMs: Long = 30_000, predicate: (SessionUiState) -> Boolean): SessionUiState =
            withContext(Dispatchers.Default) {
                withTimeout(timeoutMs) {
                    var last = vm.container.stateFlow.value
                    while (!predicate(last)) {
                        scheduler.runCurrent()
                        scheduler.advanceTimeBy(1_000)
                        delay(25)
                        last = vm.container.stateFlow.value
                    }
                    last
                }
            }

        /**
         * Every submission/retry decision is asynchronous — it arrives from
         * inside the serialized intent, once the record is reserved (null) or
         * refused (the reason). Pump the same scheduler the VM's intents run
         * on until the decision lands.
         */
        suspend fun awaitDecision(decision: CompletableDeferred<UiText?>, timeoutMs: Long = 30_000): UiText? =
            withContext(Dispatchers.Default) {
                withTimeout(timeoutMs) {
                    while (!decision.isCompleted) {
                        scheduler.runCurrent()
                        scheduler.advanceTimeBy(1_000)
                        delay(25)
                    }
                    decision.await()
                }
            }

        suspend fun submitText(target: String, text: String): UiText? {
            val decision = CompletableDeferred<UiText?>()
            vm.submitSessionText(target, text) { decision.complete(it) }
            return awaitDecision(decision)
        }

        suspend fun retryText(target: String, opId: String): UiText? {
            val decision = CompletableDeferred<UiText?>()
            vm.retrySessionText(target, opId) { decision.complete(it) }
            return awaitDecision(decision)
        }

        suspend fun sendToCurrent(target: String, opId: String): UiText? {
            val decision = CompletableDeferred<UiText?>()
            vm.sendSessionTextToCurrentFocus(target, opId) { decision.complete(it) }
            return awaitDecision(decision)
        }

        fun close() {
            vmScope.cancel()
            collectors.cancel()
        }
    }

    private fun TestScope.newHarness(): Harness {
        // Orbit reduces on Default. Keep integration timers on that same real
        // clock instead of expiring notices while this harness polls across dispatchers.
        val vmScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val engine = RecordingInputEngine()
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        LuminaDatabase.Schema.create(driver)
        val database = LuminaDatabase(driver)
        val vault = CredentialVault(database)
        val configRepository = FakeConfigRepository(LuminaConfig())
        val sessionRepository = InMemorySessionRepository()
        val coordinator =
            SessionConnectCoordinator(
                connectToHost =
                ConnectToHostUseCase(
                    configRepository,
                    NegotiateCapabilitiesUseCase(configRepository),
                    StaticVncEndpointResolver,
                ),
                sessionRepository = sessionRepository,
                vncMachineStore = VncMachineStore(sessionRepository, sessionRepository),
                configRepository = configRepository,
                credentialVault = vault,
                hostRepository = NoOpHostRepository(),
                savedHostRepository = com.lumina.ui.testing.MemorySavedHostRepository(),
            )
        val eventBus = DefaultPluginEventBus()
        val logDir = Files.createTempDirectory("lumina-literal-dispatch-test")
        val vm =
            SessionViewModel(
                sessionConnect = coordinator,
                sessionMedia = SessionMediaServices(),
                sessionInput = SessionInputActions(),
                sessionRemoteIo = SessionRemoteIo(),
                connectivity = RecordingConnectivityManager(),
                engineFactory = StaticEngineFactory(engine),
                pluginCoordinator =
                SessionPluginCoordinator(
                    DefaultPluginRegistry(UnusedPluginLoader, BuiltinPluginLoader(eventBus)),
                    eventBus,
                ),
                configRepository = configRepository,
                hostPreviewStore = HostPreviewStore(),
                interactionLogger =
                InteractionLogger(
                    JsonlEventLogWriter(logDir.resolve("events.jsonl").toString()),
                    configRepository,
                    eventBus,
                    vmScope,
                ),
                // Real bridge instance; the e2ee=false VNC fixture never reaches its FFI methods.
                rustBridge = RustEngineBridge(),
                credentialVault = vault,
                parentScope = vmScope,
                receivedFilesHistory = com.lumina.ui.platform.createReceivedFilesHistory(vmScope),
            )
        val effects = ConcurrentLinkedQueue<SessionSideEffect>()
        val collectors = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        collectors.launch { vm.container.sideEffectFlow.collect { effects.add(it) } }
        return Harness(vm, vault, engine, effects, collectors, vmScope, testScheduler)
    }

    private suspend fun Harness.connectAndAwait() {
        vm.connect(vncHost, vncProfile)
        awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
    }

    private fun companionFixture(focused: String = "0xabc", unfocused: String? = null, pasteText: Boolean = true) =
        com.lumina.engine.protocol.DesktopCompanionSnapshot(
            schema = 1,
            supported = true,
            videoEnabled = false,
            capabilities = if (pasteText) listOf("paste_text") else emptyList(),
            windows = buildList {
                unfocused?.let {
                    add(
                        com.lumina.engine.protocol.DesktopCompanionWindow(
                            address = it,
                            title = "Editor",
                            app = "gedit",
                            workspaceId = 1,
                            focused = false,
                        ),
                    )
                }
                add(
                    com.lumina.engine.protocol.DesktopCompanionWindow(
                        address = focused,
                        title = "Terminal",
                        app = "kitty",
                        workspaceId = 1,
                        focused = true,
                    ),
                )
            },
            generation = 7L,
        )

    @Test fun adjacentWorkspaceUsesDeclaredEmptySlotsInsteadOfOnlyLiveWorkspaces() = runTest {
        val harness = newHarness()
        try {
            harness.engine.companionSnapshot = companionFixture().copy(
                workspaces = listOf(
                    com.lumina.engine.protocol.DesktopCompanionWorkspace(1, "1", true, 1),
                    com.lumina.engine.protocol.DesktopCompanionWorkspace(2, "2", false, 0),
                    com.lumina.engine.protocol.DesktopCompanionWorkspace(3, "3", false, 0),
                ),
            )
            harness.connectAndAwait()
            harness.vm.refreshDesktopCompanion()
            harness.awaitFinalState { it.companion.companionSnapshot?.workspaces?.size == 3 }
            harness.vm.invokeDesktopAction(DesktopCompanionAction("shortcut", "semantic:workspace_next"))
            harness.awaitFinalState { harness.engine.desktopActions.isNotEmpty() && !it.companion.companionLoading }
            assertEquals("workspace", harness.engine.desktopActions.last().type)
            assertEquals("2", harness.engine.desktopActions.last().target)
        } finally {
            harness.close()
        }
    }

    @Test fun finishedDesktopActionFeedbackDismissesAutomatically() = runTest {
        val harness = newHarness()
        try {
            harness.engine.companionSnapshot = companionFixture()
            harness.connectAndAwait()
            harness.vm.refreshDesktopCompanion()
            harness.awaitFinalState { it.companion.companionSnapshot?.supported == true }
            harness.vm.invokeDesktopAction(DesktopCompanionAction("focus_window", "0xabc"))
            harness.awaitFinalState { harness.engine.desktopActions.isNotEmpty() && !it.companion.companionLoading }
            assertNotNull(harness.vm.container.stateFlow.value.companion.companionFeedback)
            harness.awaitFinalState(timeoutMs = 6_000) { it.companion.companionFeedback == null }
        } finally {
            harness.close()
        }
    }

    @Test fun failedDesktopActionCanBeDismissedAndDoesNotBlockFurtherInput() = runTest {
        val harness = newHarness()
        try {
            harness.engine.companionSnapshot = companionFixture()
            harness.engine.desktopActionResult = Result.failure(UnsupportedProtocolOperation("no adjacent workspace"))
            harness.connectAndAwait()
            harness.vm.refreshDesktopCompanion()
            harness.awaitFinalState { it.companion.companionSnapshot?.supported == true }
            harness.vm.invokeDesktopAction(DesktopCompanionAction("workspace", "2"))
            harness.awaitFinalState { it.companion.companionFeedback?.failed == true && !it.companion.companionLoading }
            harness.vm.dismissDesktopActionFeedback()
            harness.awaitFinalState(timeoutMs = 2_000) { it.companion.companionFeedback == null }
            assertEquals(ConnectionStatus.CONNECTED, harness.vm.container.stateFlow.value.connection.connectionStatus)
        } finally {
            harness.close()
        }
    }

    @Test fun literalTextSubmissionsRecordFailedWhenTheDispatchCannotDeliver() = runTest {
        val harness = newHarness()
        try {
            harness.engine.inputError = IllegalStateException("broken pipe")
            harness.connectAndAwait()

            assertEquals(null, harness.submitText("desktop", "hello"))

            val state = harness.awaitFinalState {
                it.companion.companionTextSubmissions["desktop"]?.singleOrNull()?.state is SessionTextDeliveryState.Failed
            }
            val record = state.companion.companionTextSubmissions["desktop"]!!.single()
            assertEquals(SessionTextRoute.LITERAL, record.route)
            assertEquals(SessionTextDeliveryState.Failed(verbatim("broken pipe")), record.state)
        } finally {
            harness.close()
        }
    }

    @Test fun deniedAppLaunchKeepsEstablishedControlsAndLiteralInputUsable() = runTest {
        assertLeafFailureKeepsControlsUsable(
            DeniedProtocolOperation("This device is not allowed to open apps. Extend its app access on the computer."),
        )
    }

    @Test fun unsupportedAppLaunchKeepsEstablishedControlsAndLiteralInputUsable() = runTest {
        assertLeafFailureKeepsControlsUsable(UnsupportedProtocolOperation("This computer does not support opening this app."))
    }

    private suspend fun TestScope.assertLeafFailureKeepsControlsUsable(error: Throwable) {
        val harness = newHarness()
        try {
            harness.engine.companionSnapshot = companionFixture(pasteText = false)
            harness.connectAndAwait()
            harness.vm.refreshDesktopCompanion()
            harness.awaitFinalState { it.companion.companionSnapshot?.supported == true }
            harness.engine.desktopActionResult = Result.failure(error)
            harness.vm.invokeDesktopAction(DesktopCompanionAction("menu_action", "launch.chatgpt"))
            val failed = harness.awaitFinalState {
                harness.engine.desktopActions.size == 1 &&
                    !it.companion.companionLoading &&
                    it.companion.companionFeedback?.failed == true
            }
            assertNull(failed.companion.companionErrorMessage, "A rejected app launch is not a disconnected companion")
            // People see the friendly wording, never the raw protocol text.
            assertEquals(com.lumina.ui.viewmodel.session.friendlyCompanionError(error.message), failed.companion.companionFeedback?.message)
            val controls = sessionControlCapabilities(
                failed.companion.companionSnapshot,
                failed.input.watchOnlyMode,
                failed.companion.companionErrorMessage,
                sunshineControllerAvailable = false,
                sunshineStreamLive = false,
                sessionConnectionAvailable = true,
            )
            assertTrue(controls.semanticActionsEnabled)
            assertTrue(controls.literalInputEnabled)

            // No metadata refresh between the refusal and the next action/input.
            harness.engine.desktopActionResult = null
            harness.vm.invokeDesktopAction(DesktopCompanionAction("focus_window", "0xabc"))
            harness.awaitFinalState { harness.engine.desktopActions.size == 2 && !it.companion.companionLoading }
            harness.vm.sendLiteralInput(listOf(SunshineInputEvent.Key(0x0D, true), SunshineInputEvent.Key(0x0D, false)))
            harness.awaitFinalState { harness.engine.sent.size == 2 }
            assertEquals(listOf<InputEvent>(InputEvent.Key(0x0D, true), InputEvent.Key(0x0D, false)), harness.engine.sent)
            assertEquals(ConnectionStatus.CONNECTED, harness.vm.container.stateFlow.value.connection.connectionStatus)
        } finally {
            harness.close()
        }
    }

    @Test fun unavailableCompanionActionStillDisablesControlsUntilRecovery() = runTest {
        val harness = newHarness()
        try {
            harness.engine.companionSnapshot = companionFixture()
            harness.connectAndAwait()
            harness.vm.refreshDesktopCompanion()
            harness.awaitFinalState { it.companion.companionSnapshot?.supported == true }
            harness.engine.desktopActionResult = Result.failure(UnavailableProtocolOperation("Desktop controls are unavailable."))
            harness.vm.invokeDesktopAction(DesktopCompanionAction("menu_action", "launch.chatgpt"))
            val unavailable = harness.awaitFinalState { it.companion.companionErrorMessage != null && !it.companion.companionLoading }
            val controls = sessionControlCapabilities(
                unavailable.companion.companionSnapshot,
                unavailable.input.watchOnlyMode,
                unavailable.companion.companionErrorMessage?.describe(),
                sunshineControllerAvailable = true,
                sunshineStreamLive = true,
                sessionConnectionAvailable = true,
            )
            assertTrue(!controls.semanticActionsEnabled && controls.literalInputEnabled)
            harness.vm.invokeDesktopAction(DesktopCompanionAction("focus_window", "0xabc")).join()
            assertEquals(1, harness.engine.desktopActions.size)
            harness.engine.desktopActionResult = null
            harness.vm.refreshDesktopCompanion()
            harness.awaitFinalState { it.companion.companionErrorMessage == null }
        } finally {
            harness.close()
        }
    }

    @Test fun trackpadMovesNeverRepublishTheWholeSessionState() = runTest {
        val harness = newHarness()
        try {
            harness.connectAndAwait()
            harness.engine.frames.value = VideoFrame(800, 400, 1L, byteArrayOf(), 3200)
            harness.awaitFinalState { harness.vm.frameFlow.value != null }
            val session = harness.vm.container.stateFlow.value
            repeat(100) { harness.vm.sendTrackpadDrag(1f, 0f, 800f, 400f).join() }
            kotlin.test.assertSame(session, harness.vm.container.stateFlow.value)
            assertTrue(harness.vm.trackpadCursorFlow.value.x > 0.5f)
            assertTrue(harness.engine.sent.filterIsInstance<InputEvent.MouseMove>().isNotEmpty())
        } finally {
            harness.close()
        }
    }

    @Test fun rightMiddleAndFractionalScrollKeepTheirWireIdentitiesAndOrdering() = runTest {
        val harness = newHarness()
        try {
            harness.connectAndAwait()
            harness.engine.frames.value = VideoFrame(800, 400, 1L, byteArrayOf(), 3200)
            harness.awaitFinalState { harness.vm.frameFlow.value != null }
            harness.vm.sendAbsoluteButtonDown(.25f, .5f, 1).join()
            harness.vm.sendAbsoluteButtonUp(1).join()
            harness.vm.sendAbsoluteButtonDown(.75f, .5f, 2).join()
            harness.vm.sendAbsoluteButtonUp(2).join()
            repeat(4) { harness.vm.sendMouseScroll(.25f, -.25f).join() }
            assertEquals(
                listOf<InputEvent>(
                    InputEvent.MouseMove(200, 200, 800, 400),
                    InputEvent.MouseButton(1, true),
                    InputEvent.MouseButton(1, false),
                    InputEvent.MouseMove(600, 200, 800, 400),
                    InputEvent.MouseButton(2, true),
                    InputEvent.MouseButton(2, false),
                    InputEvent.MouseScroll(1, -1),
                ),
                harness.engine.sent,
            )
        } finally {
            harness.close()
        }
    }

    @Test fun switchingToWatchOnlyReleasesHeldMouseAndKeyboardWithoutAnotherGesture() = runTest {
        val harness = newHarness()
        try {
            harness.connectAndAwait()
            harness.engine.frames.value = VideoFrame(800, 400, 1L, byteArrayOf(), 3200)
            harness.awaitFinalState { harness.vm.frameFlow.value != null }
            harness.vm.sendAbsoluteButtonDown(.25f, .5f, 2).join()
            harness.vm.sendRemoteKeyDown(17).join()
            harness.vm.sendRemoteKeyDown(65).join()
            harness.vm.toggleWatchOnlyMode().join()
            harness.awaitFinalState { it.input.watchOnlyMode }
            harness.awaitFinalState {
                harness.engine.sent.contains(InputEvent.MouseButton(2, false)) && harness.engine.sent.contains(InputEvent.Key(65, false, 0))
            }
            assertTrue(harness.engine.sent.contains(InputEvent.MouseButton(2, false)))
            assertTrue(harness.engine.sent.contains(InputEvent.Key(17, false, 0)))
            assertTrue(harness.engine.sent.contains(InputEvent.Key(65, false, 0)))
            val count = harness.engine.sent.size
            harness.vm.sendAbsoluteButtonDown(.5f, .5f, 0).join()
            harness.vm.sendRemoteKeyDown(66).join()
            assertEquals(count, harness.engine.sent.size, "Watch only must release old input while refusing new presses")
        } finally {
            harness.close()
        }
    }

    @Test fun physicalPointerFailureStopsTheBatchAndReportsTheControlDenial() = runTest {
        val harness = newHarness()
        try {
            harness.connectAndAwait()
            harness.engine.frames.value = VideoFrame(800, 400, 1L, byteArrayOf(), 3200)
            harness.awaitFinalState { harness.vm.frameFlow.value != null }
            harness.engine.inputError = IllegalStateException("Another viewer currently controls this computer")

            harness.vm.sendAbsoluteButtonDown(.25f, .5f, 0).join()
            val notice = harness.vm.container.stateFlow.value.input.literalInputInterruption
            assertNotNull(notice)
            assertText(
                Res.string.msg_input_couldn_t_reach_the_computer,
                notice.lastReason,
                "Another viewer currently controls this computer",
            )
            assertEquals(1, harness.engine.sendAttempts.get(), "A rejected move must not be followed by button-down")
            assertTrue(harness.engine.sent.isEmpty())

            harness.engine.inputError = null
            harness.vm.sendAbsoluteButtonDown(.25f, .5f, 0).join()
            harness.vm.sendAbsoluteButtonUp(0).join()
            assertEquals(
                listOf<InputEvent>(
                    InputEvent.MouseMove(200, 200, 800, 400),
                    InputEvent.MouseButton(0, true),
                    InputEvent.MouseButton(0, false),
                ),
                harness.engine.sent,
            )
        } finally {
            harness.close()
        }
    }

    @Test fun failedPointerMovesNeverRaiseTheInterruptionLine() = runTest {
        val harness = newHarness()
        try {
            harness.engine.inputError = IllegalStateException("broken pipe")
            harness.connectAndAwait()

            // A hover over the remote picture is a move-only batch: transient
            // pointer samples carry nothing user-owned, so a dead transport
            // must NOT raise "Input interrupted - some keys may have reached
            // the computer" (keys, clicks, scroll and text still do).
            repeat(5) {
                harness.vm.sendLiteralInput(
                    listOf(SunshineInputEvent.MoveAbsolute(0.25f * it, 0.5f), SunshineInputEvent.MoveRelative(0f, 0f)),
                )
            }

            harness.awaitFinalState { _ -> harness.engine.sendAttempts.get() >= 5 }
            assertEquals(null, harness.vm.container.stateFlow.value.input.literalInputInterruption)
            assertTrue(harness.sideEffects().none { it is SessionSideEffect.ShowToast })

            // The FIRST real key batch still surfaces the consolidated line.
            harness.vm.sendLiteralInput(listOf(SunshineInputEvent.Key(0x0D, true)))
            harness.awaitFinalState { it.input.literalInputInterruption != null }
            assertEquals(1, harness.vm.container.stateFlow.value.input.literalInputInterruption!!.failures)
        } finally {
            harness.close()
        }
    }

    @Test fun repeatedRawInputFailuresUpdateOneConsolidatedLineNotToasts() = runTest {
        val harness = newHarness()
        try {
            harness.engine.inputError = IllegalStateException("broken pipe")
            harness.connectAndAwait()

            repeat(3) {
                harness.vm.sendLiteralInput(listOf(SunshineInputEvent.Key(0x0D, true), SunshineInputEvent.Key(0x0D, false)))
            }

            val state = harness.awaitFinalState { it.input.literalInputInterruption?.failures == 3 }
            val notice = state.input.literalInputInterruption
            assertNotNull(notice, "three interrupted batches surface ONE consolidated state")
            assertEquals(3, notice.failures)
            assertEquals(3, notice.details.size, "every batch’s per-event detail stays reachable")
            assertText(Res.string.msg_input_couldn_t_reach_the_computer, notice.lastReason, "broken pipe")
            assertTrue(
                harness.sideEffects().none { it is SessionSideEffect.ShowToast },
                "raw-input failures never stack snackbars — the state line replaces them",
            )
        } finally {
            harness.close()
        }
    }

    @Test fun sunshineOnlyConnectionDoesNotReportPointerFailuresBeforeVideoInputIsLive() = runTest {
        val harness = newHarness()
        try {
            val hostId = "sunshine://omarchy.test"
            harness.vm.connect(
                hostId,
                ConnectionProfile(id = "sunshine-omarchy", name = "omarchy", hostId = hostId),
            )
            harness.awaitFinalState { it.connection.sunshineOnly && it.connection.connectionStatus == ConnectionStatus.CONNECTED }

            // The Sunshine-only screen is marked connected for navigation, but
            // it has no session MSG_INPUT route while video is still starting.
            // Repeated canvas pointer events must not create hundreds of
            // misleading failures before the person can control the host.
            List(12) {
                harness.vm.sendLiteralInput(listOf(SunshineInputEvent.MoveAbsolute(0.5f, 0.5f)))
            }.joinAll()

            assertNull(harness.vm.container.stateFlow.value.input.literalInputInterruption)
            assertEquals(0, harness.engine.sendAttempts.get())
        } finally {
            harness.close()
        }
    }

    @Test fun sunshineOnlyConnectionRecognizesSavedPairingBeforeItsFirstProbe() = runTest {
        val harness = newHarness()
        try {
            val hostId = "sunshine://omarchy.test"
            harness.vault.saveSunshineIdentity(hostId, "omarchy", "saved-identity")
            harness.vm.connect(hostId, ConnectionProfile(id = "sunshine-omarchy", name = "omarchy", hostId = hostId))

            val state = harness.awaitFinalState {
                it.connection.sunshineOnly && it.connection.connectionStatus == ConnectionStatus.CONNECTED
            }
            assertTrue(state.video.sunshineIdentityAvailable, "A saved paired host must not briefly claim pairing is required")
        } finally {
            harness.close()
        }
    }

    @Test fun pairedSunshineOnlyConnectionAttemptsVideoWithoutScreenComposition() = runTest {
        val harness = newHarness()
        try {
            val hostId = "sunshine://omarchy.test"
            harness.vault.saveSunshineIdentity(hostId, "omarchy", "saved-identity")
            harness.vm.connect(hostId, ConnectionProfile(id = "sunshine-omarchy", name = "omarchy", hostId = hostId))

            val state = harness.awaitFinalState {
                it.connection.sunshineOnly &&
                    it.connection.connectionStatus == ConnectionStatus.CONNECTED &&
                    it.video.sunshineErrorMessage != null
            }
            assertTrue(state.video.sunshineIdentityAvailable)
            assertTrue(state.video.sunshineErrorMessage != null, state.video.sunshineErrorMessage.describe())
        } finally {
            harness.close()
        }
    }

    @Test fun aMidBatchStopRecordsAnUncertainDetailAndNeverAutoRetries() = runTest {
        val harness = newHarness()
        try {
            // The press goes out; the key-up's send fails mid-batch.
            harness.engine.failFromSentCount = 1
            harness.connectAndAwait()

            harness.vm.sendLiteralInput(listOf(SunshineInputEvent.Key(0x0D, true), SunshineInputEvent.Key(0x0D, false)))

            val state = harness.awaitFinalState { it.input.literalInputInterruption != null }
            val detail = state.input.literalInputInterruption!!.lastReason
            assertText(Res.string.msg_input_outcome_uncertain, detail, 1, 2, "broken pipe")
            assertTrue(
                harness.sideEffects().none { it is SessionSideEffect.ShowToast },
                "the uncertain outcome updates the consolidated line, not a toast",
            )
            assertEquals(
                listOf<InputEvent>(InputEvent.Key(0x0D, true)),
                harness.engine.sent,
                "exactly the delivered prefix went out — the ambiguous rest is never replayed",
            )
        } finally {
            harness.close()
        }
    }

    @Test fun deliveredLiteralInputArrivesMappedThroughTheSessionReferenceFrame() = runTest {
        val harness = newHarness()
        try {
            harness.connectAndAwait()

            harness.vm.sendLiteralInput(
                listOf(SunshineInputEvent.MoveAbsolute(0.5f, 0.5f), SunshineInputEvent.Button(0, true)),
            )

            harness.awaitFinalState { _ -> harness.engine.sent.isNotEmpty() }
            // No displays are known on this fixture, so the documented fallback
            // frame (1920×1080) places the center touch at (960, 540) — and the
            // move now CARRIES that frame so the host maps it explicitly.
            assertEquals(
                listOf(
                    InputEvent.MouseMove(960, 540, SESSION_INPUT_REFERENCE_WIDTH, SESSION_INPUT_REFERENCE_HEIGHT),
                    InputEvent.MouseButton(0, true),
                ),
                harness.engine.sent,
            )
            assertEquals(null, harness.vm.container.stateFlow.value.input.literalInputInterruption, "a delivered batch raises no notice")
            assertTrue(harness.sideEffects().none { it is SessionSideEffect.ShowToast }, "A delivered batch posts no toast")
        } finally {
            harness.close()
        }
    }

    /**
     * The reviewers' interleaving through the REAL view model: a key-down is
     * parked mid-delivery on the gated engine transport, its key-up and a
     * move are enqueued as separate Orbit intents, then the gate opens.
     *
     * PRE-FIX (executable): the release intent ran while the press was
     * parked mid-delivery, planned its release against the
     * still-uncommitted ledger (Op.Pass) and overtook the press onto the
     * wire — the engine recorded the key-up BEFORE the key-down, and the
     * press's late commit left the ledger holding a stale Ctrl. The
     * dispatcher's exclusive input transaction makes every intent wait for
     * the whole previous transaction instead.
     */
    @Test fun concurrentLiteralBatchesThroughTheRealViewModelSerializeOntoTheWire() = runTest {
        val harness = newHarness()
        try {
            harness.connectAndAwait()
            val gate = CompletableDeferred<Unit>()
            harness.engine.sendGate = gate

            harness.vm.sendLiteralInput(listOf(SunshineInputEvent.Key(0x11, true)))
            harness.vm.sendLiteralInput(listOf(SunshineInputEvent.Key(0x11, false)))
            harness.vm.sendLiteralInput(listOf(SunshineInputEvent.MoveAbsolute(0.5f, 0.5f)))

            harness.awaitFinalState { _ -> harness.engine.sendAttempts.get() == 1 }

            // The press is parked mid-delivery; the queued release and move
            // have not entered the transport (pre-fix the release overtook the
            // press and the wire order inverted).
            assertEquals(1, harness.engine.sendAttempts.get(), "only the parked press entered the transport")
            assertTrue(harness.engine.sent.isEmpty(), "no event traveled yet")

            gate.complete(Unit)

            harness.awaitFinalState { _ -> harness.engine.sent.size == 3 }
            assertEquals(
                listOf(
                    InputEvent.Key(0x11, true),
                    InputEvent.Key(0x11, false),
                    InputEvent.MouseMove(960, 540, SESSION_INPUT_REFERENCE_WIDTH, SESSION_INPUT_REFERENCE_HEIGHT),
                ),
                harness.engine.sent,
                "the press strictly precedes its release; every batch landed whole",
            )
        } finally {
            harness.close()
        }
    }

    /**
     * Teardown independence: emergency closure never waits behind a stalled
     * input delivery. close() and the teardown lane do not acquire the
     * dispatcher's exclusive transaction — cancelling the lifecycle job
     * promptly cancels the parked dispatch (its uncommitted batch leaves the
     * ledger untouched) and the engine teardown completes while the
     * transport is still gated.
     */
    @Test fun closingTheSessionDoesNotWaitBehindAStalledInputDelivery() = runTest {
        val harness = newHarness()
        try {
            harness.connectAndAwait()
            val gate = CompletableDeferred<Unit>()
            harness.engine.sendGate = gate
            harness.vm.sendLiteralInput(listOf(SunshineInputEvent.Key(0x11, true)))
            harness.awaitFinalState { _ -> harness.engine.sendAttempts.get() == 1 }

            harness.vm.close() // returns immediately; teardown never acquires the input boundary

            harness.awaitFinalState(timeoutMs = 15_000) { _ -> harness.engine.disconnectCount.get() == 1 }
            assertTrue(!gate.isCompleted, "close did not need the stalled delivery to finish")
            assertTrue(harness.engine.sent.isEmpty(), "the parked batch never committed or traveled")
        } finally {
            harness.close()
        }
    }

    @Test fun oversizedLiteralSubmissionIsRejectedBeforeAnythingIsSentOrRecorded() = runTest {
        val harness = newHarness()
        try {
            harness.connectAndAwait()

            // The literal route's own 16 KiB bound, refused BEFORE the draft
            // would clear: the decision callback carries the reason so the
            // composer keeps the text, and nothing is dispatched or recorded.
            val rejection = harness.submitText("desktop", "x".repeat(LITERAL_MAX_TEXT_BYTES + 1))

            assertText(Res.string.msg_text_is_too_long_to_type, rejection, LITERAL_MAX_TEXT_BYTES, message = "reason names the limit")
            assertTrue(harness.engine.sent.isEmpty(), "nothing was dispatched")
            harness.vm.container.stateFlow.value.let { state ->
                assertTrue(state.companion.companionTextSubmissions.isEmpty(), "no record was created")
            }
        } finally {
            harness.close()
        }
    }

    @Test fun fullUnresolvedHistoryRejectsFurtherSubmissionsWithAnActionableReason() = runTest {
        val harness = newHarness()
        try {
            harness.connectAndAwait()

            repeat(MAX_TEXT_SUBMISSIONS_PER_TARGET) { index ->
                assertEquals(null, harness.submitText("desktop", "note-$index"))
                harness.awaitFinalState { it.companion.companionTextSubmissions["desktop"].orEmpty().size == index + 1 }
            }

            // Eight unresolved (sent-quiet, never acknowledged) records fill
            // the target: a ninth submission is refused with the actionable
            // reason instead of silently evicting the oldest pending text —
            // and the refusal keeps the composer's draft.
            val rejection = harness.submitText("desktop", "one-too-many")

            assertText(Res.string.msg_delivery_history_is_full_clear_or, rejection, message = "actionable reason")
            assertEquals(
                MAX_TEXT_SUBMISSIONS_PER_TARGET,
                harness.vm.container.stateFlow.value.companion.companionTextSubmissions["desktop"]!!.size,
            )
        } finally {
            harness.close()
        }
    }

    @Test fun companionRouteRejectsOversizedTextWithTheCompanionLimit() = runTest {
        val harness = newHarness()
        try {
            harness.engine.companionSnapshot = companionFixture()
            harness.connectAndAwait()
            harness.vm.refreshDesktopCompanion()
            harness.awaitFinalState { it.companion.companionSnapshot?.supported == true }

            val rejection = harness.submitText("0xabc", "x".repeat(COMPANION_MAX_TEXT_BYTES + 1))

            assertText(
                Res.string.msg_text_is_too_long_for_the,
                rejection,
                COMPANION_MAX_TEXT_BYTES,
                message = "reason names the wire limit",
            )
            assertTrue(harness.engine.sent.isEmpty(), "nothing was dispatched")
        } finally {
            harness.close()
        }
    }

    @Test fun staleDestinationFailuresRecordTheCurrentTargetForExplicitRetargeting() = runTest {
        val harness = newHarness()
        try {
            harness.engine.companionSnapshot = companionFixture()
            harness.engine.correlatedResult = Result.failure(
                com.lumina.engine.protocol.DesktopCompanionStaleDestinationException(
                    currentTarget = "0xdef",
                    currentGeneration = 12L,
                    message = "stale paste destination",
                ),
            )
            harness.connectAndAwait()
            harness.vm.refreshDesktopCompanion()
            harness.awaitFinalState { it.companion.companionSnapshot?.supported == true }

            assertEquals(null, harness.submitText("0xabc", "hello"))

            val state = harness.awaitFinalState {
                it.companion.companionTextSubmissions["0xabc"]?.singleOrNull()?.state is SessionTextDeliveryState.Failed
            }
            val record = state.companion.companionTextSubmissions["0xabc"]!!.single()
            val failure = record.state as SessionTextDeliveryState.Failed
            assertText(
                Res.string.msg_the_destination_changed_is_focused_now,
                failure.reason,
                "0xdef",
                message = "the failure names the current focus",
            )
            // The record captured the focused-window identity it was bound
            // to; a retry re-sends to THAT target, never silently retargeted.
            assertEquals("0xabc", record.expectedTarget)
            assertEquals(7L, record.expectedGeneration)
        } finally {
            harness.close()
        }
    }

    @Test fun staleTargetSubmissionIsRefusedWithTheDraftKeptAndNothingRecorded() = runTest {
        val harness = newHarness()
        try {
            // The composer keyed its draft by 0xabc, but 0xdef is focused now.
            harness.engine.companionSnapshot = companionFixture(focused = "0xdef", unfocused = "0xabc")
            harness.connectAndAwait()
            harness.vm.refreshDesktopCompanion()
            harness.awaitFinalState { it.companion.companionSnapshot?.supported == true }

            val rejection = harness.submitText("0xabc", "hello")

            assertText(Res.string.msg_the_destination_changed_is_focused_now, rejection, "0xdef", message = "the refusal names the focus")
            assertTrue(
                harness.vm.container.stateFlow.value.companion.companionTextSubmissions.isEmpty(),
                "nothing was recorded — the composer keeps its draft",
            )
            assertEquals(0, harness.engine.correlatedCalls.get(), "no paste was sent")
            assertTrue(harness.engine.sent.isEmpty(), "nothing traveled on any route")
        } finally {
            harness.close()
        }
    }

    @Test fun boundCompanionRetryRefusesWhenTheRouteIsUnavailableAndKeepsTheRecord() = runTest {
        val harness = newHarness()
        try {
            // A companion-bound record whose delivery failed.
            harness.engine.companionSnapshot = companionFixture()
            harness.engine.correlatedResult = Result.failure(IllegalStateException("host busy"))
            harness.connectAndAwait()
            harness.vm.refreshDesktopCompanion()
            harness.awaitFinalState { it.companion.companionSnapshot?.supported == true }
            assertEquals(null, harness.submitText("0xabc", "hello"))
            val failed = harness.awaitFinalState {
                it.companion.companionTextSubmissions["0xabc"]?.singleOrNull()?.state is SessionTextDeliveryState.Failed
            }
            val record = failed.companion.companionTextSubmissions["0xabc"]!!.single()
            assertEquals("0xabc", record.expectedTarget, "the record keeps its captured destination")

            // The companion route goes away (capabilities changed).
            harness.engine.companionSnapshot = companionFixture(pasteText = false)
            harness.vm.refreshDesktopCompanion()
            harness.awaitFinalState { it.companion.companionSnapshot?.capabilities?.contains("paste_text") != true }
            val correlatedBefore = harness.engine.correlatedCalls.get()

            val refusal = harness.retryText("0xabc", record.opId)

            assertText(Res.string.msg_the_original_window_can_t_be, refusal, message = "retry refuses with a clear reason")
            val after = harness.vm.container.stateFlow.value
            val kept = after.companion.companionTextSubmissions["0xabc"]!!.single()
            assertEquals(record.opId, kept.opId, "the record is kept")
            assertEquals(record.state, kept.state, "the record is untouched by the refusal")
            assertEquals("host busy", (kept.state as SessionTextDeliveryState.Failed).reason.describe())
            assertEquals(correlatedBefore, harness.engine.correlatedCalls.get(), "retry never dispatched anything")
            assertTrue(harness.engine.sent.isEmpty(), "no silent literal fallback typed into the current focus")
        } finally {
            harness.close()
        }
    }

    @Test fun explicitSendToTheFocusedWindowRecordsANewUnboundSubmission() = runTest {
        val harness = newHarness()
        try {
            // From the same strait as the refused retry: a companion-bound
            // failed record with the companion route unavailable.
            harness.engine.companionSnapshot = companionFixture()
            harness.engine.correlatedResult = Result.failure(IllegalStateException("host busy"))
            harness.connectAndAwait()
            harness.vm.refreshDesktopCompanion()
            harness.awaitFinalState { it.companion.companionSnapshot?.supported == true }
            assertEquals(null, harness.submitText("0xabc", "hello"))
            val failed = harness.awaitFinalState {
                it.companion.companionTextSubmissions["0xabc"]?.singleOrNull()?.state is SessionTextDeliveryState.Failed
            }
            val oldOpId = failed.companion.companionTextSubmissions["0xabc"]!!.single().opId
            harness.engine.companionSnapshot = companionFixture(pasteText = false)
            harness.vm.refreshDesktopCompanion()
            harness.awaitFinalState { it.companion.companionSnapshot?.capabilities?.contains("paste_text") != true }

            val decision = harness.sendToCurrent("0xabc", oldOpId)

            assertEquals(null, decision, "the explicit opt-in is accepted")
            val state = harness.awaitFinalState {
                it.companion.companionTextSubmissions["0xabc"]?.singleOrNull()?.state is SessionTextDeliveryState.SentUnacknowledged
            }
            val record = state.companion.companionTextSubmissions["0xabc"]!!.single()
            assertTrue(record.opId != oldOpId, "a NEW submission is recorded")
            assertEquals(SessionTextRoute.LITERAL, record.route, "the opt-in travels the literal route")
            assertEquals(null, record.expectedTarget, "the new submission is honestly unbound")
            assertEquals("hello", record.text)
            assertTrue(harness.engine.sent.isNotEmpty(), "the text really went out")
        } finally {
            harness.close()
        }
    }

    @Test fun literalRetryReplacesItsRecordThroughTheLiteralRoute() = runTest {
        val harness = newHarness()
        try {
            harness.engine.inputError = IllegalStateException("broken pipe")
            harness.connectAndAwait()
            assertEquals(null, harness.submitText("desktop", "hello"))
            val failed = harness.awaitFinalState {
                it.companion.companionTextSubmissions["desktop"]?.singleOrNull()?.state is SessionTextDeliveryState.Failed
            }
            val oldOpId = failed.companion.companionTextSubmissions["desktop"]!!.single().opId

            // The transport heals; the retry re-sends as a NEW literal record.
            harness.engine.inputError = null
            val decision = harness.retryText("desktop", oldOpId)

            assertEquals(null, decision, "a literal record retries over the literal route")
            val state = harness.awaitFinalState {
                it.companion.companionTextSubmissions["desktop"]?.singleOrNull()?.state is SessionTextDeliveryState.SentUnacknowledged
            }
            val record = state.companion.companionTextSubmissions["desktop"]!!.single()
            assertTrue(record.opId != oldOpId, "the retry replaces its record with a fresh operation id")
            assertEquals(SessionTextRoute.LITERAL, record.route)
            assertEquals("hello", record.text)
            assertTrue(harness.engine.sent.isNotEmpty(), "the retry really dispatched")
        } finally {
            harness.close()
        }
    }

    @Test fun aSessionChangeUnderAReservedPasteSettlesItInsteadOfStickingAsSending() = runTest {
        val harness = newHarness()
        try {
            harness.engine.companionSnapshot = companionFixture()
            harness.engine.correlatedResult = Result.success(
                com.lumina.engine.protocol.DesktopCompanionActionResult(
                    operationId = "ignored",
                    snapshot = companionFixture(),
                ),
            )
            harness.connectAndAwait()
            harness.vm.refreshDesktopCompanion()
            harness.awaitFinalState { it.companion.companionSnapshot?.supported == true }

            // The paste parks inside the host call; the connection drops while
            // the reserved record is in flight.
            val gate = CompletableDeferred<Unit>()
            harness.engine.correlatedGate = gate
            assertEquals(null, harness.submitText("0xabc", "hello"))
            harness.awaitFinalState {
                it.companion.companionTextSubmissions["0xabc"]?.singleOrNull()?.state == SessionTextDeliveryState.Sending
            }
            harness.vm.disconnect()
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.DISCONNECTED }
            gate.complete(Unit)

            // Settled FAILED with the uncertainty named — never stuck Sending.
            val state = harness.awaitFinalState {
                it.companion.companionTextSubmissions["0xabc"]?.singleOrNull()?.state is SessionTextDeliveryState.Failed
            }
            val record = state.companion.companionTextSubmissions["0xabc"]!!.single()
            assertEquals("hello", record.text, "the user’s text survives")
            assertTrue(
                (record.state as SessionTextDeliveryState.Failed).reason.isText(Res.string.msg_the_connection_changed_while_this_text_2),
                "the failure names the uncertainty",
            )
        } finally {
            harness.close()
        }
    }

    @Test fun racingSubmissionsWithOneSlotLeftAdmitExactlyOne() = runTest {
        val harness = newHarness()
        try {
            harness.connectAndAwait()
            repeat(MAX_TEXT_SUBMISSIONS_PER_TARGET - 1) { index ->
                assertEquals(null, harness.submitText("desktop", "note-$index"))
                harness.awaitFinalState { it.companion.companionTextSubmissions["desktop"].orEmpty().size == index + 1 }
            }

            // Two submissions race for the last slot from independent
            // threads. The check-and-reserve runs inside one serialized
            // intent per submission, so exactly one is admitted; the loser is
            // REFUSED (its draft survives) instead of evicting the winner or
            // an older unresolved record.
            val decisions = listOf(CompletableDeferred<UiText?>(), CompletableDeferred<UiText?>())
            withContext(Dispatchers.Default) {
                launch { harness.vm.submitSessionText("desktop", "racer-a") { decisions[0].complete(it) } }
                launch { harness.vm.submitSessionText("desktop", "racer-b") { decisions[1].complete(it) } }
            }
            val outcomes = listOf(harness.awaitDecision(decisions[0]), harness.awaitDecision(decisions[1]))

            assertEquals(1, outcomes.count { it == null }, "exactly one submission is admitted: $outcomes")
            val refused = outcomes.single { it != null }!!

            val state = harness.awaitFinalState {
                it.companion.companionTextSubmissions["desktop"].orEmpty().size == MAX_TEXT_SUBMISSIONS_PER_TARGET
            }
            val texts = state.companion.companionTextSubmissions["desktop"]!!.map { it.text }
            assertEquals(MAX_TEXT_SUBMISSIONS_PER_TARGET, texts.size)
            assertTrue(
                ("racer-a" in texts) xor ("racer-b" in texts),
                "exactly one racer’s text was recorded: $texts",
            )
        } finally {
            harness.close()
        }
    }

    @Test fun failedRecordsAreNeverSilentlyRemovedAndOneDismissalFreesExactlyOneSlot() = runTest {
        val harness = newHarness()
        try {
            harness.engine.inputError = IllegalStateException("broken pipe")
            harness.connectAndAwait()

            repeat(MAX_TEXT_SUBMISSIONS_PER_TARGET) { index ->
                assertEquals(null, harness.submitText("desktop", "failing-$index"))
                harness.awaitFinalState {
                    it.companion.companionTextSubmissions["desktop"]?.any { r ->
                        r.text == "failing-$index" &&
                            r.state is SessionTextDeliveryState.Failed
                    } ==
                        true
                }
            }

            // Eight FAILED records: the ninth is refused and NOTHING is removed.
            val rejection = harness.submitText("desktop", "ninth")
            assertText(Res.string.msg_delivery_history_is_full_clear_or, rejection)
            assertEquals(
                (0 until MAX_TEXT_SUBMISSIONS_PER_TARGET).map { "failing-$it" },
                harness.vm.container.stateFlow.value.companion.companionTextSubmissions["desktop"]!!.map { it.text },
                "no failed record was silently removed",
            )

            // The user dismisses one record: exactly one slot frees.
            val dismissed = harness.vm.container.stateFlow.value.companion.companionTextSubmissions["desktop"]!!.first().opId
            harness.vm.dismissSessionText("desktop", dismissed)
            harness.awaitFinalState {
                it.companion.companionTextSubmissions["desktop"].orEmpty().size == MAX_TEXT_SUBMISSIONS_PER_TARGET - 1
            }

            assertEquals(null, harness.submitText("desktop", "ninth"), "the freed slot admits the new submission")
            harness.awaitFinalState { it.companion.companionTextSubmissions["desktop"].orEmpty().size == MAX_TEXT_SUBMISSIONS_PER_TARGET }
            assertEquals(
                MAX_TEXT_SUBMISSIONS_PER_TARGET,
                harness.vm.container.stateFlow.value.companion.companionTextSubmissions["desktop"]!!.size,
            )
        } finally {
            harness.close()
        }
    }

    // ── Stand-ins ─────────────────────────────────────

    private class StaticEngineFactory(private val engine: ProtocolEngine) : ProtocolEngineFactory {
        override fun create(transport: TransportType, capabilities: com.lumina.domain.model.Capability): ProtocolEngine = engine
        override fun supportedTransports(): List<TransportType> = listOf(TransportType.VNC)
    }

    private class RecordingConnectivityManager : ConnectivityManager {
        override fun observeConnectionState(): Flow<ConnectionState> = MutableStateFlow(ConnectionState())
        override suspend fun discoverHosts(forceLocalDiscovery: Boolean, localOnly: Boolean): List<RemoteHost> = emptyList()

        override suspend fun connectP2P(hostId: String): P2PSession = P2PSession(sessionId = "s", localEndpoint = "l", remoteEndpoint = "r")
        override suspend fun connectViaRelay(hostId: String, relayUrl: String): RelaySession =
            RelaySession(sessionId = "s", relayUrl = relayUrl, token = "t")

        override suspend fun enableTailscale(): Result<Unit> = Result.success(Unit)
        override suspend fun enableWireGuard(config: String): Result<Unit> = Result.success(Unit)
    }

    /** Always resolves the fixture VNC host directly, never touching the network. */
    private object StaticVncEndpointResolver : HostEndpointResolver {
        override suspend fun resolve(hostId: String, profile: ConnectionProfile): Result<ResolvedEndpoint> =
            Result.success(ResolvedEndpoint(hostAddress = "vnc://box.local:5900", path = ConnectivityPath.MANUAL))
    }

    private class InMemorySessionRepository :
        SessionRepository,
        MachineLifecycleRepository {
        private val profiles = mutableListOf<ConnectionProfile>()
        override fun observeActiveSession(): Flow<NegotiatedSession?> = MutableStateFlow(null)
        override fun observeMetrics(): Flow<StreamMetrics> = MutableStateFlow(StreamMetrics())
        override suspend fun getProfiles(): List<ConnectionProfile> = profiles.toList()
        override suspend fun saveProfile(profile: ConnectionProfile) {
            profiles.removeAll { it.id == profile.id }
            profiles.add(profile)
        }

        override suspend fun deleteProfile(id: String) {
            profiles.removeAll { it.id == id }
        }

        override suspend fun saveMachineAtomic(profile: ConnectionProfile, host: RemoteHost?, vncPassword: String?, sshPassword: String?, rdpPassword: String?) {
            saveProfile(profile)
        }

        override suspend fun deleteMachineCascade(hostId: String) {
            profiles.clear()
        }

        override suspend fun profileForHostId(hostId: String): ConnectionProfile? =
            profiles.firstOrNull { it.hostId == hostId || it.id == hostId }
    }

    /** Dynamic (non-builtin) plugin loads never happen in these scenarios. */
    private object UnusedPluginLoader : PluginLoader {
        override suspend fun load(metadata: PluginMetadata, bytes: ByteArray): LuminaPlugin =
            throw IllegalStateException("Dynamic plugin loading is not part of these scenarios")
        override suspend fun unload(pluginId: String) = Unit
        override fun loadedPlugins(): List<PluginMetadata> = emptyList()
    }
}
