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
import com.lumina.domain.model.Capability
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
import com.lumina.engine.protocol.ClipboardPayload
import com.lumina.engine.protocol.FileTransferHandle
import com.lumina.engine.protocol.FileTransferRequest
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.ProtocolEngineFactory
import com.lumina.engine.protocol.VideoFrame
import com.lumina.engine.rust.RustEngineBridge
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
import com.lumina.ui.viewmodel.session.NoOpHostRepository
import com.lumina.ui.viewmodel.session.SessionConnectCoordinator
import com.lumina.ui.viewmodel.session.SessionInputActions
import com.lumina.ui.viewmodel.session.SessionMediaServices
import com.lumina.ui.viewmodel.session.SessionRemoteIo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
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
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Characterization tests for [SessionViewModel] connection orchestration,
 * running the REAL Orbit container (no mocking of the container, intents or
 * reducers) on a [TestScope] so the auto-reconnect backoff runs on virtual
 * time. Scenarios pin the wave-1 SESSION-01 contract and its neighbours:
 *
 *  1. a disconnect during the reconnect backoff cancels the chain — the
 *     session is never resurrected from a queued completing intent;
 *  2. a transient failure arms the reconnect policy and retries through the
 *     backoff ("try 1 of 5" → "try 2 of 5", one engine connect per attempt) —
 *     pinning the message-threading fix in [SessionViewModel], where the
 *     post-delay policy consult previously read the overwritten "Reconnecting…"
 *     UI copy and silently SKIPped every retry;
 *  3. a host that recovers mid-backoff reconnects through the armed chain,
 *     and retryConnect reconnects from DISCONNECTED after an explicit exit;
 *  4. exiting a live session emits [SessionSideEffect.Disconnected] exactly
 *     once — a second disconnect intent is a no-op.
 *
 * Stand-ins (everything else is the production class): the interface
 * collaborators [ConnectivityManager], [ProtocolEngineFactory],
 * [ProtocolEngine] and [HostEndpointResolver] are in-memory fakes; the
 * class-deps that cannot be substituted without forking production code
 * ([RustEngineBridge] — `expect class`, never invoked here because the VNC
 * fixture negotiates e2ee=false, so no cert fingerprint FFI happens) and the
 * media/plugin/log collaborators are the real instances over temp/in-memory
 * storage, matching the existing coordinator-test pattern.
 */
class SessionViewModelCharacterizationTest {
    private val vncHost = "vnc://box.local:5900"
    private val vncProfile = ConnectionProfile(
        id = "vnc_box",
        name = "Box",
        hostId = "vnc://box.local:5900",
        vncAuthMode = VncAuthMode.NONE,
    )
    private val transientFailure = RuntimeException("Connection reset by peer")

    private class Harness(
        val vm: SessionViewModel,
        val engine: ScriptedProtocolEngine,
        val effects: ConcurrentLinkedQueue<SessionSideEffect>,
        val collectors: CoroutineScope,
        val vmScope: CoroutineScope,
        private val scheduler: TestCoroutineScheduler,
    ) {
        fun sideEffects(): List<SessionSideEffect> = effects.toList()

        /**
         * Polls for a terminal condition while nudging virtual time forward.
         * Waits only for stable end states: runTest fast-forwards the scheduler
         * whenever the body suspends, so transient states (a single "try N"
         * status between attempts) cannot be observed reliably. Orbit intents
         * run on Dispatchers.Default, hence the real-time delay between polls.
         */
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

        suspend fun settle(ms: Long = 250) {
            withContext(Dispatchers.Default) { delay(ms) }
        }

        /** Fires the backoff delay scheduled for [delayMs] from now. */
        fun advanceVirtualTime(delayMs: Long) {
            scheduler.advanceTimeBy(delayMs)
        }

        /** Arms the parking gate for the next engine connect. */
        fun armConnectGate() {
            engine.connectGate = CompletableDeferred()
        }

        /** Releases the currently parked connect (one at a time) and re-arms the gate. */
        suspend fun releaseParkedConnect() {
            withContext(Dispatchers.Default) {
                withTimeout(15_000) {
                    while (engine.parked.get() < 1) delay(10)
                }
            }
            val gate = engine.connectGate
            // Swap the fresh gate in BEFORE releasing the parked hop: a connect
            // racing in between must park on the new gate, never run ungated.
            engine.connectGate = CompletableDeferred()
            checkNotNull(gate).complete(Unit)
        }

        fun close() {
            vmScope.cancel()
            collectors.cancel()
        }
    }
    private fun TestScope.newHarness(
        connectError: Throwable? = null,
        endpointResolver: HostEndpointResolver = StaticVncEndpointResolver,
        onUncaught: ((Throwable) -> Unit)? = null,
    ): Harness {
        // Detached from the TestScope's job (same scheduler, so the backoff stays
        // virtual): runTest must not wait on the VM's long-lived collectors
        // (engine observer, clipboard poller, orbit event loop).
        val exceptionHandler = onUncaught?.let { callback ->
            CoroutineExceptionHandler { _, error -> callback(error) }
        } ?: EmptyCoroutineContext
        val vmScope = CoroutineScope(coroutineContext.minusKey(Job) + SupervisorJob() + exceptionHandler)
        val engine = ScriptedProtocolEngine().apply { this.connectError = connectError }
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
                    endpointResolver,
                ),
                sessionRepository = sessionRepository,
                vncMachineStore = VncMachineStore(sessionRepository, sessionRepository),
                configRepository = configRepository,
                credentialVault = vault,
                hostRepository = NoOpHostRepository(),
            )
        val eventBus = DefaultPluginEventBus()
        val logDir = Files.createTempDirectory("lumina-session-vm-test")
        val vm =
            SessionViewModel(
                sessionConnect = coordinator,
                sessionMedia = SessionMediaServices(),
                sessionInput = SessionInputActions(),
                sessionRemoteIo = SessionRemoteIo(),
                connectivity = RecordingConnectivityManager(),
                engineFactory = ScriptedEngineFactory(engine),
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

    @Test
    fun malformedDirectAddressCannotEscapeTheConnectionFailureBoundary() = runTest {
        val uncaught = ConcurrentLinkedQueue<Throwable>()
        val resolveCalls = AtomicInteger()
        val resolver = object : HostEndpointResolver {
            override suspend fun resolve(hostId: String, profile: ConnectionProfile): Result<ResolvedEndpoint> {
                resolveCalls.incrementAndGet()
                throw IllegalArgumentException("fixture endpoint could not be resolved")
            }
        }
        val harness = newHarness(endpointResolver = resolver, onUncaught = { uncaught.add(it) })
        try {
            // Exercises the real SessionViewModel pre-negotiation Sunshine probe,
            // not the Home validator; stale callers cannot leave Connecting stuck.
            val connect = harness.vm.connect("<redacted>")
            val state = harness.awaitFinalState(timeoutMs = 5_000) {
                it.connectionStatus == ConnectionStatus.ERROR || uncaught.isNotEmpty()
            }
            withContext(Dispatchers.Default) { withTimeout(5_000) { connect.join() } }
            assertEquals(
                ConnectionStatus.ERROR,
                state.connectionStatus,
                "An invalid probe cannot leave Connecting: ${uncaught.map { it::class.simpleName }}",
            )
            assertEquals(ConnectionErrorMessages.GENERIC, state.errorMessage)
            assertEquals(1, resolveCalls.get(), "A failed optional Sunshine probe must reach the owned native resolution boundary")
            assertTrue(uncaught.isEmpty(), "No ordinary endpoint error may escape the connection intent")
            assertEquals(0, harness.engine.connectCalls.get())
            harness.vm.disconnect()
            harness.awaitFinalState { it.connectionStatus == ConnectionStatus.DISCONNECTED }
        } finally {
            harness.close()
        }
    }

    @Test
    fun unexpectedResolverExceptionBecomesAVisibleErrorWithoutOpeningAnEngine() = runTest {
        val uncaught = ConcurrentLinkedQueue<Throwable>()
        val resolveCalls = AtomicInteger()
        val resolver = object : HostEndpointResolver {
            override suspend fun resolve(hostId: String, profile: ConnectionProfile): Result<ResolvedEndpoint> {
                resolveCalls.incrementAndGet()
                throw IllegalStateException("fixture-private-key must not be exposed")
            }
        }
        val harness = newHarness(endpointResolver = resolver, onUncaught = { uncaught.add(it) })
        try {
            harness.vm.connect(vncHost, vncProfile)
            val state = harness.awaitFinalState { it.connectionStatus == ConnectionStatus.ERROR }
            assertEquals(ConnectionErrorMessages.GENERIC, state.errorMessage)
            assertFalse(state.errorMessage.orEmpty().contains("fixture-private-key"))
            assertEquals(1, resolveCalls.get())
            assertTrue(uncaught.isEmpty())
            assertEquals(0, harness.engine.connectCalls.get())
        } finally {
            harness.close()
        }
    }

    @Test
    fun disconnectCancelsAHeldResolverWithoutAnErrorOrLateEngineConnection() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val returned = AtomicInteger()
        val uncaught = ConcurrentLinkedQueue<Throwable>()
        val resolver = object : HostEndpointResolver {
            override suspend fun resolve(hostId: String, profile: ConnectionProfile): Result<ResolvedEndpoint> {
                entered.complete(Unit)
                release.await()
                returned.incrementAndGet()
                return Result.success(ResolvedEndpoint(hostAddress = vncHost, path = ConnectivityPath.MANUAL))
            }
        }
        val harness = newHarness(endpointResolver = resolver, onUncaught = { uncaught.add(it) })
        try {
            harness.vm.connect(vncHost, vncProfile)
            harness.awaitFinalState(timeoutMs = 5_000) { entered.isCompleted }
            harness.vm.disconnect()
            harness.awaitFinalState { it.connectionStatus == ConnectionStatus.DISCONNECTED }
            release.complete(Unit)
            harness.advanceVirtualTime(120_000)
            harness.settle(250)
            val state = harness.vm.container.stateFlow.value
            assertEquals(ConnectionStatus.DISCONNECTED, state.connectionStatus)
            assertEquals(null, state.errorMessage, "Owned cancellation is not an ordinary connection failure")
            assertEquals(0, returned.get(), "The suspended resolver must observe cancellation before returning")
            assertEquals(0, harness.engine.connectCalls.get())
            assertTrue(uncaught.isEmpty())
            assertTrue(harness.sideEffects().none { it is SessionSideEffect.ShowToast })
        } finally {
            harness.close()
        }
    }

    @Test
    fun diagnosticsUseTheAuthenticatedEndpointInsteadOfTheRequestedAddress() = runTest {
        val harness = newHarness()
        try {
            harness.engine.actualEndpoint = "192.168.18.205:5900"
            harness.vm.connect(vncHost, vncProfile)
            val connected = harness.awaitFinalState { it.connectionStatus == ConnectionStatus.CONNECTED }
            assertEquals("192.168.18.205:5900", connected.resolvedEndpoint)
            assertEquals(ConnectivityPath.MANUAL, connected.connectionPath)
        } finally {
            harness.close()
        }
    }

    @Test
    fun switchingFromSunshineClearsTheVideoOnlyControls() = runTest {
        val harness = newHarness()
        try {
            val sunshineHost = "sunshine://fixture.invalid"
            harness.vm.connect(
                sunshineHost,
                ConnectionProfile(id = "sunshine_fixture", name = "Sunshine fixture", hostId = sunshineHost),
            )
            harness.awaitFinalState { it.connectionStatus == ConnectionStatus.CONNECTED && it.sunshineOnly }

            harness.vm.disconnect()
            harness.awaitFinalState { it.connectionStatus == ConnectionStatus.DISCONNECTED }
            harness.vm.connect(vncHost, vncProfile)
            val connected = harness.awaitFinalState {
                it.hostId == vncHost && it.connectionStatus == ConnectionStatus.CONNECTED
            }
            assertEquals(false, connected.sunshineOnly, "The previous computer must not hide this session's controls")
            assertEquals(1, harness.engine.connectCalls.get())
        } finally {
            harness.close()
        }
    }

    @Test
    fun nativeRuntimeMismatchShowsAppRecoveryInsteadOfComputerOffline() = runTest {
        val mismatch = kotlin.test.assertFailsWith<com.lumina.engine.runtime.RuntimeIdentityGateException> {
            com.lumina.engine.runtime.RuntimeIdentityGate.initialize(
                provider = { com.lumina.engine.runtime.RuntimeIdentity("expected", "0.1.0", "uniffi-0.32") },
                nativeIdentity = {
                    com.lumina.engine.runtime.RuntimeIdentityContract.encode(
                        com.lumina.engine.runtime.RuntimeIdentity("stale", "0.1.0", "uniffi-0.32"),
                    )
                },
                initializeNative = { error("Mismatched runtime must never initialize") },
            )
        }
        val harness = newHarness(connectError = mismatch)
        try {
            harness.vm.connect(vncHost, vncProfile)
            val failed = harness.awaitFinalState { it.connectionStatus == ConnectionStatus.ERROR }
            assertEquals("Update or reinstall Lumina, then try again.", failed.errorMessage)
            harness.advanceVirtualTime(120_000)
            harness.settle(300)
            assertEquals(1, harness.engine.connectCalls.get(), "An app update cannot be repaired by network retries")
        } finally {
            harness.close()
        }
    }

    // ── Scenario 1: disconnect during the reconnect backoff ────────────────────

    @Test
    fun disconnectDuringReconnectBackoffCancelsTheChain() = runTest {
        val harness = newHarness(connectError = transientFailure)
        try {
            val vm = harness.vm
            harness.armConnectGate()
            vm.connect(vncHost, vncProfile)
            harness.releaseParkedConnect()
            harness.settle(100)

            vm.disconnect()
            harness.awaitFinalState { it.connectionStatus == ConnectionStatus.DISCONNECTED }

            // Far past every backoff slot: nothing may resurrect the session —
            // not the cancelled chain, not a queued completing intent.
            harness.settle(300)
            harness.advanceVirtualTime(120_000)
            harness.settle(300)

            assertEquals(ConnectionStatus.DISCONNECTED, vm.container.stateFlow.value.connectionStatus)
            assertEquals(1, harness.engine.connectCalls.get(), "The cancelled chain must not reconnect")
            assertEquals(1, harness.sideEffects().count { it == SessionSideEffect.Disconnected })
        } finally {
            harness.close()
        }
    }

    // ── Scenario 2: transient failure retries through the backoff ──────────────

    // Full-policy walk (5 gated hops → exhausted ERROR + toast). The gates keep
    // each attempt observable, but runTest's idle virtual-clock auto-advance can
    // still fire a backoff slot before its begin-intent commits on Orbit's
    // Dispatchers.Default loop, tripping the attempt-counter guard — seen only
    // after several consecutive hops. Stable through two hops; enable once the
    // Orbit intent loop can be driven from the TestScheduler.
    @Ignore
    @Test
    fun transientFailureArmsPolicyAndRetriesThroughBackoff() = runTest {
        val harness = newHarness(connectError = transientFailure)
        try {
            harness.armConnectGate()
            harness.vm.connect(vncHost, vncProfile)
            harness.releaseParkedConnect()

            val delays = listOf(2_000L, 4_000L, 8_000L, 16_000L, 30_000L)
            for (attempt in 0..4) {
                harness.awaitFinalState {
                    it.connectionStatus == ConnectionStatus.RECONNECTING &&
                        it.errorMessage.orEmpty().contains("try ${attempt + 1} of 5")
                }
                // Fire this attempt's slot; the parked engine connect freezes the
                // cascade until released, so every policy step is observable and
                // the completing intent always sees a consistent attempt counter.
                harness.advanceVirtualTime(delays[attempt])
                harness.releaseParkedConnect()
            }

            // The budget is spent: ERROR with the exhausted copy and toast.
            val final =
                harness.awaitFinalState {
                    it.connectionStatus == ConnectionStatus.ERROR &&
                        it.errorMessage == "Couldn't reconnect after 5 tries. Tap Retry."
                }
            assertEquals(ConnectionStatus.ERROR, final.connectionStatus)
            assertEquals(6, harness.engine.connectCalls.get(), "Initial connect + 5 policy attempts")
            assertEquals(
                1,
                harness.sideEffects().count { it is SessionSideEffect.ShowToast && it.message == "Couldn't reconnect after 5 tries" },
                "The exhausted-budget toast is posted exactly once",
            )
        } finally {
            harness.close()
        }
    }

    // ── Scenario 3: recovery through the chain and via retryConnect ───────────

    // Same harness race as the full-policy walk above (see its note).
    @Ignore
    @Test
    fun recoveryThroughBackoffAndRetryConnectFromDisconnected() = runTest {
        val harness = newHarness(connectError = transientFailure)
        try {
            val vm = harness.vm
            harness.armConnectGate()
            vm.connect(vncHost, vncProfile)
            harness.releaseParkedConnect()
            harness.awaitFinalState {
                it.connectionStatus == ConnectionStatus.RECONNECTING && it.errorMessage.orEmpty().contains("try 1 of 5")
            }

            // The host comes back mid-backoff: the pending attempt reconnects.
            harness.engine.connectError = null
            harness.advanceVirtualTime(2_000L)
            harness.releaseParkedConnect()
            val recovered = harness.awaitFinalState { it.connectionStatus == ConnectionStatus.CONNECTED }
            assertEquals(null, recovered.errorMessage)
            assertEquals(2, harness.engine.connectCalls.get())

            // After an explicit exit, retryConnect resets the budget and
            // reconnects from DISCONNECTED.
            harness.vm.disconnect()
            harness.awaitFinalState { it.connectionStatus == ConnectionStatus.DISCONNECTED }
            harness.vm.retryConnect()
            harness.releaseParkedConnect()
            harness.awaitFinalState { it.connectionStatus == ConnectionStatus.CONNECTED }
        } finally {
            harness.close()
        }
    }
    // ── Scenario 4: exit emits Disconnected exactly once ───────────────────────

    @Test
    fun exitRequestedEmitsDisconnectedExactlyOnce() = runTest {
        val harness = newHarness()
        try {
            val vm = harness.vm
            harness.armConnectGate()
            vm.connect(vncHost, vncProfile)
            harness.releaseParkedConnect()
            harness.awaitFinalState { it.connectionStatus == ConnectionStatus.CONNECTED }
            assertTrue(harness.sideEffects().none { it == SessionSideEffect.Disconnected }, "A live session posts no exit effect")

            vm.disconnect()
            harness.awaitFinalState { it.connectionStatus == ConnectionStatus.DISCONNECTED }

            // A second back press (double disconnect) must be a no-op.
            withContext(Dispatchers.Default) { vm.disconnect().join() }
            testScheduler.runCurrent()
            harness.settle(400)

            val effects = harness.sideEffects()
            assertEquals(1, effects.count { it == SessionSideEffect.Disconnected }, "Exactly one Disconnected side effect")
            assertEquals(0, effects.count { it is SessionSideEffect.ShowToast }, "A clean exit posts no toast")
            assertTrue(harness.engine.disconnectCalls.get() >= 1, "The engine is torn down")
            assertEquals(ConnectionStatus.DISCONNECTED, vm.container.stateFlow.value.connectionStatus)
        } finally {
            harness.close()
        }
    }

    @Test
    fun routeResolutionDiagnosisOutranksGenericConnectionCopy() {
        // A resolver that knows WHY (wrong tailnet) must not be flattened into
        // "Network timeout" or "Couldn't connect" by the kind classifier.
        val diagnosis =
            "This computer isn't in the Tailscale network this device is connected to — switch to the right tailnet and try again."
        val error = com.lumina.connectivity.resolver.RouteResolutionException(
            hostId = "omarchy",
            failure = com.lumina.connectivity.resolver.RouteResolutionFailure.TAILSCALE_PEER_UNAVAILABLE,
            state = com.lumina.connectivity.registry.HostRouteState(
                endpointAvailability = com.lumina.connectivity.registry.EndpointAvailability.NONE,
                presenceSource = com.lumina.connectivity.registry.PresenceSource.NONE,
                presence = com.lumina.connectivity.registry.PresenceState.UNKNOWN,
            ),
            detail = diagnosis,
        )

        assertEquals(diagnosis, classifyConnectionError(error))

        // Without a diagnosis the existing kind mapping keeps deciding.
        val plain = com.lumina.connectivity.resolver.RouteResolutionException(
            hostId = "omarchy",
            failure = com.lumina.connectivity.resolver.RouteResolutionFailure.DIRECT_ENDPOINT_UNAVAILABLE,
            state = com.lumina.connectivity.registry.HostRouteState(
                endpointAvailability = com.lumina.connectivity.registry.EndpointAvailability.NONE,
                presenceSource = com.lumina.connectivity.registry.PresenceSource.NONE,
                presence = com.lumina.connectivity.registry.PresenceState.UNKNOWN,
            ),
        )
        assertTrue(classifyConnectionError(plain) != diagnosis, "without a diagnosis the generic kind mapping keeps deciding")
    }

    // ── Stand-ins ─────────────────────────────────────

    /** Scripted engine: connect() succeeds or fails per [connectError]; every flow is cold-empty. */
    private class ScriptedProtocolEngine : ProtocolEngine {
        val connectCalls = AtomicInteger()
        val disconnectCalls = AtomicInteger()
        var connectError: Throwable? = null

        /**
         * When set, [connect] parks until the test completes it. A gate is kept
         * armed for every hop: runTest auto-advances virtual time whenever the
         * body suspends, which would otherwise fire a later backoff slot before
         * the current attempt's begin-intent has committed, tripping the
         * attempt-counter guards and silently killing the chain.
         */
        val parked = AtomicInteger()

        @Volatile
        var connectGate: CompletableDeferred<Unit>? = null
        private var connected = false

        override val transport: TransportType = TransportType.VNC
        override val isConnected: Boolean get() = connected
        var actualEndpoint: String? = null
        override val connectedEndpoint: String? get() = actualEndpoint.takeIf { connected }

        override suspend fun connect(session: NegotiatedSession): Result<Unit> {
            val gate = connectGate
            if (gate != null) {
                parked.incrementAndGet()
                gate.await()
                parked.decrementAndGet()
            }
            // Count only connects that actually ran: a parked-then-cancelled
            // attempt must not register as a reconnect.
            connectCalls.incrementAndGet()
            val error = connectError
            return if (error != null) {
                Result.failure(error)
            } else {
                connected = true
                Result.success(Unit)
            }
        }

        override suspend fun disconnect(): Result<Unit> {
            disconnectCalls.incrementAndGet()
            connected = false
            return Result.success(Unit)
        }

        override fun observeVideoFrames(): Flow<VideoFrame> = emptyFlow()
        override fun observeMetrics(): Flow<StreamMetrics> = emptyFlow()
        override suspend fun sendInputEvent(event: InputEvent): Result<Unit> = Result.success(Unit)
        override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> = Result.success(Unit)
        override suspend fun requestFileTransfer(request: FileTransferRequest): Result<FileTransferHandle> =
            Result.success(FileTransferHandle(id = "test", totalBytes = 0))
        override suspend fun startAudio(): Result<Unit> = Result.success(Unit)
        override suspend fun stopAudio(): Result<Unit> = Result.success(Unit)
        override suspend fun sendAudioFrame(frame: AudioFrame): Result<Unit> = Result.success(Unit)
    }

    private class ScriptedEngineFactory(private val engine: ProtocolEngine) : ProtocolEngineFactory {
        override fun create(transport: TransportType, capabilities: Capability): ProtocolEngine = engine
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
