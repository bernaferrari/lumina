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
import com.lumina.engine.protocol.FileTransferHandle
import com.lumina.engine.protocol.FileTransferRequest
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.ProtocolEngineFactory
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
import com.lumina.ui.preview.HostPreviewStore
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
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
import kotlin.test.assertTrue

/**
 * Honest literal-input dispatch through the real [SessionViewModel] (real Orbit
 * container, real session-owned dispatcher): a batch the transport cannot
 * deliver surfaces as an explicit failure — a toast for raw input, a FAILED
 * text record for submissions — never a quiet success, and a delivered batch
 * arrives mapped through the session's reference frame.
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

        var companionSnapshot: com.lumina.engine.protocol.DesktopCompanionSnapshot? = null
        var correlatedResult: Result<com.lumina.engine.protocol.DesktopCompanionActionResult>? = null

        override val transport: TransportType = TransportType.VNC
        override val isConnected: Boolean = true

        override suspend fun connect(session: NegotiatedSession): Result<Unit> = Result.success(Unit)
        override fun observeVideoFrames(): Flow<VideoFrame> = emptyFlow()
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
        ): Result<com.lumina.engine.protocol.DesktopCompanionActionResult> = correlatedResult
            ?: Result.failure(UnsupportedProtocolOperation("Desktop companion is unavailable for this transport"))

        override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> = Result.success(Unit)
        override suspend fun requestFileTransfer(request: FileTransferRequest): Result<FileTransferHandle> =
            Result.success(FileTransferHandle(id = "test", totalBytes = 0))

        override suspend fun startAudio(): Result<Unit> = Result.success(Unit)
        override suspend fun stopAudio(): Result<Unit> = Result.success(Unit)
        override suspend fun sendAudioFrame(frame: AudioFrame): Result<Unit> = Result.success(Unit)
    }

    private class Harness(
        val vm: SessionViewModel,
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

        fun close() {
            vmScope.cancel()
            collectors.cancel()
        }
    }

    private fun TestScope.newHarness(): Harness {
        val vmScope = CoroutineScope(coroutineContext.minusKey(Job) + SupervisorJob())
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
            )
        val eventBus = DefaultPluginEventBus()
        val logDir = Files.createTempDirectory("lumina-literal-dispatch-test")
        val vm =
            SessionViewModel(
                sessionConnect = coordinator,
                sessionMedia = SessionMediaServices(vmScope),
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
            )
        val effects = ConcurrentLinkedQueue<SessionSideEffect>()
        val collectors = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        collectors.launch { vm.container.sideEffectFlow.collect { effects.add(it) } }
        return Harness(vm, engine, effects, collectors, vmScope, testScheduler)
    }

    private suspend fun Harness.connectAndAwait() {
        vm.connect(vncHost, vncProfile)
        awaitFinalState { it.connectionStatus == ConnectionStatus.CONNECTED }
    }

    @Test fun literalTextSubmissionsRecordFailedWhenTheDispatchCannotDeliver() = runTest {
        val harness = newHarness()
        try {
            harness.engine.inputError = IllegalStateException("broken pipe")
            harness.connectAndAwait()

            harness.vm.submitSessionText("desktop", "hello")

            val state = harness.awaitFinalState { it.companionTextSubmissions["desktop"].orEmpty().isNotEmpty() }
            val record = state.companionTextSubmissions["desktop"]!!.single()
            assertEquals(SessionTextRoute.LITERAL, record.route)
            assertEquals(SessionTextDeliveryState.Failed("broken pipe"), record.state)
        } finally {
            harness.close()
        }
    }

    @Test fun rawLiteralInputSurfacesAToastWhenTheBatchCannotBeDelivered() = runTest {
        val harness = newHarness()
        try {
            harness.engine.inputError = IllegalStateException("broken pipe")
            harness.connectAndAwait()

            harness.vm.sendLiteralInput(listOf(SunshineInputEvent.Key(0x0D, true), SunshineInputEvent.Key(0x0D, false)))

            harness.awaitFinalState { _ -> harness.sideEffects().any { it is SessionSideEffect.ShowToast } }
            val toast = harness.sideEffects().filterIsInstance<SessionSideEffect.ShowToast>().single()
            assertEquals("Input couldn’t reach the computer: broken pipe", toast.message)
        } finally {
            harness.close()
        }
    }

    @Test fun aMidBatchStopSurfacesAnUncertainOutcomeAndNeverAutoRetries() = runTest {
        val harness = newHarness()
        try {
            // The press goes out; the key-up's send fails mid-batch.
            harness.engine.failFromSentCount = 1
            harness.connectAndAwait()

            harness.vm.sendLiteralInput(listOf(SunshineInputEvent.Key(0x0D, true), SunshineInputEvent.Key(0x0D, false)))

            harness.awaitFinalState { _ -> harness.sideEffects().any { it is SessionSideEffect.ShowToast } }
            val toast = harness.sideEffects().filterIsInstance<SessionSideEffect.ShowToast>().single()
            assertTrue(toast.message.startsWith("Input outcome is uncertain: 1 of 2 events"), toast.message)
            assertTrue(toast.message.contains("broken pipe"), toast.message)
            assertTrue(toast.message.contains("Nothing was re-sent automatically"), toast.message)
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
            // have not entered the transport (pre-fix the release overtook
            // the press and the wire order inverted).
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
            // would clear: the reason comes back synchronously so the composer
            // keeps the text, and nothing is dispatched or recorded.
            val rejection = harness.vm.submitSessionText("desktop", "x".repeat(LITERAL_MAX_TEXT_BYTES + 1))

            assertTrue(rejection != null && rejection.contains("$LITERAL_MAX_TEXT_BYTES bytes"), "reason names the limit: $rejection")
            assertTrue(harness.engine.sent.isEmpty(), "nothing was dispatched")
            harness.vm.container.stateFlow.value.let { state ->
                assertTrue(state.companionTextSubmissions.isEmpty(), "no record was created")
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
                assertEquals(null, harness.vm.submitSessionText("desktop", "note-$index"))
                harness.awaitFinalState { it.companionTextSubmissions["desktop"].orEmpty().size == index + 1 }
            }

            // Eight unresolved (sent-quiet, never acknowledged) records fill
            // the target: a ninth submission is rejected with the actionable
            // reason instead of silently evicting the oldest pending text.
            val rejection = harness.vm.submitSessionText("desktop", "one-too-many")

            assertTrue(rejection != null && rejection.contains("Delivery history is full"), "actionable reason: $rejection")
            assertEquals(MAX_TEXT_SUBMISSIONS_PER_TARGET, harness.vm.container.stateFlow.value.companionTextSubmissions["desktop"]!!.size)
        } finally {
            harness.close()
        }
    }

    @Test fun companionRouteRejectsOversizedTextWithTheCompanionLimit() = runTest {
        val harness = newHarness()
        try {
            harness.engine.companionSnapshot = com.lumina.engine.protocol.DesktopCompanionSnapshot(
                schema = 1,
                supported = true,
                videoEnabled = false,
                capabilities = listOf("paste_text"),
                windows = listOf(
                    com.lumina.engine.protocol.DesktopCompanionWindow(
                        address = "0xabc",
                        title = "Terminal",
                        app = "kitty",
                        workspaceId = 1,
                        focused = true,
                    ),
                ),
                generation = 7L,
            )
            harness.connectAndAwait()
            harness.vm.refreshDesktopCompanion()
            harness.awaitFinalState { it.companionSnapshot?.supported == true }

            val rejection = harness.vm.submitSessionText("0xabc", "x".repeat(COMPANION_MAX_TEXT_BYTES + 1))

            assertTrue(
                rejection != null && rejection.contains("$COMPANION_MAX_TEXT_BYTES bytes"),
                "reason names the wire limit: $rejection",
            )
            assertTrue(harness.engine.sent.isEmpty(), "nothing was dispatched")
        } finally {
            harness.close()
        }
    }

    @Test fun staleDestinationFailuresRecordTheCurrentTargetForExplicitRetargeting() = runTest {
        val harness = newHarness()
        try {
            harness.engine.companionSnapshot = com.lumina.engine.protocol.DesktopCompanionSnapshot(
                schema = 1,
                supported = true,
                videoEnabled = false,
                capabilities = listOf("paste_text"),
                windows = listOf(
                    com.lumina.engine.protocol.DesktopCompanionWindow(
                        address = "0xabc",
                        title = "Terminal",
                        app = "kitty",
                        workspaceId = 1,
                        focused = true,
                    ),
                ),
                generation = 7L,
            )
            harness.engine.correlatedResult = Result.failure(
                com.lumina.engine.protocol.DesktopCompanionStaleDestinationException(
                    currentTarget = "0xdef",
                    currentGeneration = 12L,
                    message = "stale paste destination",
                ),
            )
            harness.connectAndAwait()
            harness.vm.refreshDesktopCompanion()
            harness.awaitFinalState { it.companionSnapshot?.supported == true }

            assertEquals(null, harness.vm.submitSessionText("0xabc", "hello"))

            val state = harness.awaitFinalState { it.companionTextSubmissions["0xabc"].orEmpty().isNotEmpty() }
            val record = state.companionTextSubmissions["0xabc"]!!.single()
            val failure = record.state as SessionTextDeliveryState.Failed
            assertTrue(failure.reason.contains("0xdef"), "the failure names the current focus: ${failure.reason}")
            // The record captured the focused-window identity it was bound
            // to; a retry re-sends to THAT target, never silently retargeted.
            assertEquals("0xabc", record.expectedTarget)
            assertEquals(7L, record.expectedGeneration)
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

        override suspend fun saveMachineAtomic(profile: ConnectionProfile, host: RemoteHost?, vncPassword: String?, sshPassword: String?) {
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
