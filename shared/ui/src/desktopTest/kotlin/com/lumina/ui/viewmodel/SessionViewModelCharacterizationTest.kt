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
import com.lumina.domain.model.RemoteDisplay
import com.lumina.domain.model.RemoteHost
import com.lumina.domain.model.ResolvedEndpoint
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.TransportType
import com.lumina.domain.model.VncAuthMode
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.repository.MachineLifecycleRepository
import com.lumina.domain.repository.SessionRepository
import com.lumina.domain.security.CredentialVault
import com.lumina.domain.usecase.NegotiateCapabilitiesUseCase
import com.lumina.engine.files.ReceivedFileSource
import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.ClipboardPayload
import com.lumina.engine.protocol.ConnectionEvent
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionOperation
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.FailedProtocolOperation
import com.lumina.engine.protocol.FileTransferHandle
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.FileTransferRequest
import com.lumina.engine.protocol.FileTransferState
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.ProtocolEngineFactory
import com.lumina.engine.protocol.RemoteDirectoryListing
import com.lumina.engine.protocol.VideoFrame
import com.lumina.engine.rust.RustEngineBridge
import com.lumina.eventlog.InteractionLogger
import com.lumina.eventlog.JsonlEventLogWriter
import com.lumina.plugins.DefaultPluginEventBus
import com.lumina.plugins.SessionPluginCoordinator
import com.lumina.ui.di.luminaRootModule
import com.lumina.ui.platform.ReceivedFileExportOutcome
import com.lumina.ui.platform.ReceivedFilesHistory
import com.lumina.ui.platform.createReceivedFilesHistory
import com.lumina.ui.preview.HostPreviewStore
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_conn_interrupted_check
import com.lumina.ui.res.msg_couldn_t_reconnect_after_tries
import com.lumina.ui.res.msg_couldn_t_reconnect_after_tries_tap_retry
import com.lumina.ui.res.msg_finishing
import com.lumina.ui.res.pio_file_saved
import com.lumina.ui.text.UiText
import com.lumina.ui.text.assertText
import com.lumina.ui.text.describe
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import com.lumina.ui.viewmodel.NOT_PAIRED_TEXT
import com.lumina.ui.viewmodel.connectionErrorText
import com.lumina.ui.viewmodel.session.FakeConfigRepository
import com.lumina.ui.viewmodel.session.NoOpHostRepository
import com.lumina.ui.viewmodel.session.SessionConnectCoordinator
import com.lumina.ui.viewmodel.session.SessionEnvironment
import com.lumina.ui.viewmodel.session.SessionInputActions
import com.lumina.ui.viewmodel.session.SessionMediaServices
import com.lumina.ui.viewmodel.session.SessionPersistence
import com.lumina.ui.viewmodel.session.SessionRemoteIo
import com.lumina.ui.viewmodel.session.SessionServices
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.KoinApplication
import org.koin.core.qualifier.named
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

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
 * ([RustEngineBridge] — `expect class`; the VNC
 * fixtures negotiate e2ee=false, while one pin-validation control calls only
 * the actual public-certificate fingerprint function without opening a viewer) and the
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

    @Test
    fun reusingTheViewModelResetsDisplayIdentityForAnotherHostButKeepsItForTheSameHost() = runTest {
        for (sameHost in listOf(false, true)) {
            val harness = newHarness(realTime = true)
            try {
                harness.engine.displays.value = listOf(RemoteDisplay(0, 1920, 1080, "DP-1"), RemoteDisplay(1, 1280, 720, "DP-2"))
                harness.vm.connect(vncHost, vncProfile)
                harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED && it.display.displays.size == 2 }
                harness.vm.selectDisplay(1).join()
                harness.awaitFinalState { it.display.selectedDisplayName == "DP-2" }
                harness.vm.disconnect().join()
                harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.DISCONNECTED }

                harness.engine.displays.value = if (sameHost) {
                    listOf(RemoteDisplay(0, 1920, 1080, "DP-1"), RemoteDisplay(7, 1280, 720, "DP-2"))
                } else {
                    listOf(RemoteDisplay(0, 2560, 1440, "HDMI-A-1"))
                }
                if (sameHost) {
                    harness.vm.retryConnect()
                } else {
                    val next = "vnc://other.local:5900"
                    harness.vm.connect(next, vncProfile.copy(id = "other", hostId = next, name = "Other"))
                }
                val state = harness.awaitFinalState {
                    it.connection.connectionStatus == ConnectionStatus.CONNECTED &&
                        it.display.selectedDisplayName == (if (sameHost) "DP-2" else "HDMI-A-1")
                }
                assertEquals(if (sameHost) 7 else 0, state.display.selectedDisplayIndex)
            } finally {
                harness.close()
            }
        }
    }

    private class Harness(
        val vm: SessionViewModel,
        val engine: ScriptedProtocolEngine,
        val effects: ConcurrentLinkedQueue<SessionSideEffect>,
        val collectors: CoroutineScope,
        val vmScope: CoroutineScope,
        private val scheduler: TestCoroutineScheduler,
        val productionKoin: KoinApplication? = null,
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
        suspend fun releaseParkedConnect(timeoutMs: Long = 15_000) {
            withContext(Dispatchers.Default) {
                withTimeout(timeoutMs) {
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
            productionKoin?.close()
        }
    }
    private fun TestScope.newHarness(
        connectError: Throwable? = null,
        endpointResolver: HostEndpointResolver = StaticVncEndpointResolver,
        onUncaught: ((Throwable) -> Unit)? = null,
        realTime: Boolean = false,
        config: LuminaConfig = LuminaConfig(),
        replacementEngine: ProtocolEngine? = null,
        loggerScope: CoroutineScope? = null,
        receivedFilesHistory: ReceivedFilesHistory? = null,
        useProductionKoinFactory: Boolean = false,
        native: Boolean = false,
        secondReplacementEngine: ProtocolEngine? = null,
        configOverride: ConfigRepository? = null,
    ): Harness {
        // Detached from the TestScope's job (same scheduler, so the backoff stays
        // virtual): runTest must not wait on the VM's long-lived collectors
        // (engine observer, clipboard poller, orbit event loop).
        val exceptionHandler = onUncaught?.let { callback ->
            CoroutineExceptionHandler { _, error -> callback(error) }
        } ?: EmptyCoroutineContext
        val vmContext = if (realTime) Dispatchers.Default else coroutineContext.minusKey(Job)
        val vmScope = CoroutineScope(vmContext + SupervisorJob() + exceptionHandler)
        val engine = ScriptedProtocolEngine(if (native) TransportType.QUIC else TransportType.VNC).apply {
            this.connectError = connectError
        }
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        LuminaDatabase.Schema.create(driver)
        val database = LuminaDatabase(driver)
        val vault = CredentialVault(database)
        val configRepository = configOverride ?: FakeConfigRepository(config)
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
                savedHostRepository = com.lumina.ui.testing.MemorySavedHostRepository(),
            )
        val eventBus = DefaultPluginEventBus()
        val logDir = Files.createTempDirectory("lumina-session-vm-test")
        val media = SessionMediaServices()
        val input = SessionInputActions()
        val remoteIo = SessionRemoteIo()
        val connectivity = RecordingConnectivityManager()
        val factory = ScriptedEngineFactory(engine, replacementEngine, secondReplacementEngine)
        val plugins = SessionPluginCoordinator(eventBus)
        val previews = HostPreviewStore()
        val interactionLogger = InteractionLogger(
            JsonlEventLogWriter(logDir.resolve("events.jsonl").toString()),
            configRepository,
            eventBus,
            loggerScope ?: vmScope,
        )
        // Real bridge instance; the fixture never connects or reaches its FFI methods in the graph test.
        val bridge = RustEngineBridge()
        val productionKoin = if (useProductionKoinFactory) {
            check(receivedFilesHistory == null) { "The production provider must remain unoverridden in this graph fixture" }
            koinApplication {
                allowOverride(true)
                modules(
                    luminaRootModule(),
                    module {
                        single<CoroutineScope>(named("main")) { vmScope }
                        single<SessionConnectCoordinator> { coordinator }
                        single<SessionMediaServices> { media }
                        single<SessionInputActions> { input }
                        single<SessionRemoteIo> { remoteIo }
                        single<ConnectivityManager> { connectivity }
                        single<ProtocolEngineFactory> { factory }
                        single<SessionPluginCoordinator> { plugins }
                        single<ConfigRepository> { configRepository }
                        single<HostPreviewStore> { previews }
                        single<InteractionLogger> { interactionLogger }
                        single<RustEngineBridge> { bridge }
                        single<CredentialVault> { vault }
                    },
                )
            }
        } else {
            null
        }
        val vm = productionKoin?.koin?.get<SessionViewModel>() ?: SessionViewModel(
            services = SessionServices(connect = coordinator, media = media, input = input, remoteIo = remoteIo),
            environment = SessionEnvironment(
                connectivity = connectivity,
                engineFactory = factory,
                pluginCoordinator = plugins,
                rustBridge = bridge,
            ),
            persistence = SessionPersistence(
                configRepository = configRepository,
                credentialVault = vault,
                interactionLogger = interactionLogger,
                receivedFilesHistory = receivedFilesHistory ?: createReceivedFilesHistory(vmScope),
            ),
            parentScope = vmScope,
        )
        val effects = ConcurrentLinkedQueue<SessionSideEffect>()
        val collectors = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        collectors.launch { vm.container.sideEffectFlow.collect { effects.add(it) } }
        return Harness(vm, engine, effects, collectors, vmScope, testScheduler, productionKoin)
    }

    private val nativeHost = "native-paused-restore-fixture"
    private val nativeProfile = ConnectionProfile(id = nativeHost, name = "Native", hostId = nativeHost)
    private val nativeConfig = LuminaConfig().let { it.copy(security = it.security.copy(e2ee = false)) }
    private object StaticNativeEndpointResolver : HostEndpointResolver {
        override suspend fun resolve(hostId: String, profile: ConnectionProfile): Result<ResolvedEndpoint> =
            Result.success(ResolvedEndpoint(hostAddress = "127.0.0.1:4434", path = ConnectivityPath.MANUAL))
    }

    private suspend fun Harness.connectAndPauseNativeScreen() {
        vm.connect(nativeHost, nativeProfile)
        awaitFinalState(5_000) {
            it.connection.connectionStatus == ConnectionStatus.CONNECTED &&
                it.connection.nativeVideoSession &&
                !it.companion.companionLoading &&
                it.companion.companionSnapshot?.supported == true
        }
        vm.setDesktopVideoEnabled(false).join()
        assertFalse(vm.container.stateFlow.value.video.nativeVideoEnabled, "Initial pause must receive its successful ACK")
        assertEquals(listOf(false), engine.mediaChanges.toList())
        withContext(Dispatchers.Default) {
            withTimeout(5_000) { while (engine.connectionEvents.subscriptionCount.value == 0) delay(10) }
        }
    }

    private suspend fun Harness.retireNativeOwners(vararg owners: ScriptedProtocolEngine) {
        // Release every real fixture rendezvous before awaiting production teardown.
        owners.forEach {
            it.mediaReply?.complete(Result.success(Unit))
            it.disconnectGate?.complete(Unit)
        }
        vm.disconnect().join()
        vm.close()
        close()
        // An uncaught baseline failure can terminate the container dispatcher.
        // Retire only these stand-ins after closing it, preserving the original
        // assertion failure instead of masking it with a cleanup timeout.
        owners.forEach { it.disconnect() }
    }

    @Test
    fun nativeScrollDirectionMatchesFreshHostAcrossReconnectAndEngineRecovery() = runTest {
        for (engineRecovery in listOf(false, true)) {
            val harness = newHarness(
                endpointResolver = StaticNativeEndpointResolver,
                native = true,
                config = nativeConfig,
                realTime = true,
            )
            try {
                harness.connectAndPauseNativeScreen()
                harness.vm.toggleReverseScroll().join()
                assertTrue(harness.vm.container.stateFlow.value.input.reverseScroll)
                assertTrue(harness.engine.reversed)
                if (engineRecovery) {
                    harness.engine.connectionEvents.emit(ConnectionEvent.Reconnecting(1))
                    harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.RECONNECTING }
                    harness.engine.reversed = false // The recovered host session starts with normal direction.
                    harness.engine.connectionEvents.emit(ConnectionEvent.Reconnected)
                    harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
                } else {
                    harness.vm.retryConnect()
                    harness.awaitFinalState {
                        it.connection.connectionStatus == ConnectionStatus.CONNECTED &&
                            harness.engine.connectCalls.get() == 2
                    }
                }
                assertFalse(harness.engine.reversed)
                assertFalse(
                    harness.vm.container.stateFlow.value.input.reverseScroll,
                    "The UI cannot claim a host setting lost on reconnect",
                )
            } finally {
                harness.retireNativeOwners(harness.engine)
            }
        }
    }

    @Test
    fun nativePausedRestoreTerminalAckFailureRetiresAuthenticatedReplacement() = runTest {
        val uncaught = ConcurrentLinkedQueue<Throwable>()
        val rejected = ScriptedProtocolEngine(TransportType.QUIC).apply {
            mediaReply = CompletableDeferred()
            disconnectGate = CompletableDeferred()
        }
        val harness = newHarness(
            endpointResolver = StaticNativeEndpointResolver,
            native = true,
            config = nativeConfig,
            realTime = true,
            replacementEngine = rejected,
            onUncaught = { uncaught.add(it) },
        )
        try {
            harness.connectAndPauseNativeScreen()
            harness.engine.connectionEvents.emit(ConnectionEvent.ConnectionLost)
            withContext(Dispatchers.Default) { withTimeout(5_000) { rejected.mediaEntered.await() } }
            assertEquals(1, rejected.connectCalls.get(), "The replacement really connected before restoration")
            assertTrue(rejected.isConnected)
            assertEquals(listOf(false), rejected.mediaChanges.toList())
            rejected.mediaReply!!.complete(Result.failure(FailedProtocolOperation("The computer did not confirm the video change")))
            withContext(Dispatchers.Default) { withTimeout(5_000) { rejected.mediaReturned.await() } }
            // Genuine baseline symptom: getOrThrow escapes onSuccess before this exact owner is retired.
            val disposalEntered = withContext(Dispatchers.Default) {
                withTimeoutOrNull(5_000) { rejected.disconnectEntered.await() }
            }
            assertTrue(disposalEntered != null, "Failed restoration must retire its authenticated replacement")
            assertFalse(harness.vm.container.stateFlow.value.connection.connectionStatus == ConnectionStatus.CONNECTED)
            rejected.disconnectGate!!.complete(Unit)
            harness.awaitFinalState(5_000) {
                it.connection.connectionStatus == ConnectionStatus.ERROR && it.connection.errorMessage != null
            }
            assertFalse(rejected.isConnected, "ERROR must not retain an authenticated failed connection")
            assertTrue(uncaught.isEmpty(), "The ordinary ACK failure must reach Result failure policy")
            harness.vm.onSessionBackground()
            harness.vm.onSessionForeground()
            harness.settle(250)
            assertEquals(ConnectionStatus.ERROR, harness.vm.container.stateFlow.value.connection.connectionStatus)
            assertEquals(1, rejected.connectCalls.get(), "Terminal protocol failure cannot rearm on foreground")
        } finally {
            println(
                "paused_restore_terminal connects=${rejected.connectCalls.get()} " +
                    "disconnects=${rejected.disconnectCalls.get()} connected=${rejected.isConnected} " +
                    "uncaught=${uncaught.size} status=${harness.vm.container.stateFlow.value.connection.connectionStatus}",
            )
            harness.retireNativeOwners(harness.engine, rejected)
        }
    }

    @Test
    fun nativePausedRestoreTransientAckFailureRetriesOneFreshOwner() = runTest {
        val uncaught = ConcurrentLinkedQueue<Throwable>()
        val failed = ScriptedProtocolEngine(TransportType.QUIC).apply { mediaReply = CompletableDeferred() }
        val recovered = ScriptedProtocolEngine(TransportType.QUIC)
        val harness = newHarness(
            endpointResolver = StaticNativeEndpointResolver,
            native = true,
            config = nativeConfig,
            realTime = true,
            replacementEngine = failed,
            secondReplacementEngine = recovered,
            onUncaught = { uncaught.add(it) },
        )
        try {
            harness.connectAndPauseNativeScreen()
            harness.engine.connectionEvents.emit(ConnectionEvent.ConnectionLost)
            withContext(Dispatchers.Default) { withTimeout(5_000) { failed.mediaEntered.await() } }
            assertEquals(1, failed.connectCalls.get())
            assertTrue(failed.isConnected)
            failed.mediaReply!!.complete(Result.failure(com.lumina.engine.rust.FfiException("Video ACK timed out", code = "Timeout")))
            harness.awaitFinalState(10_000) {
                it.connection.connectionStatus == ConnectionStatus.CONNECTED &&
                    recovered.connectCalls.get() == 1 &&
                    !it.companion.companionLoading
            }
            assertFalse(failed.isConnected, "Failed restoration must retire the exact connected owner")
            assertTrue(recovered.isConnected)
            assertEquals(1, failed.connectCalls.get())
            assertEquals(1, recovered.connectCalls.get(), "Existing retry policy creates one fresh owner")
            assertEquals(listOf(false), recovered.mediaChanges.toList(), "Recovery must preserve the requested pause")
            assertFalse(harness.vm.container.stateFlow.value.video.nativeVideoEnabled)
            assertEquals(null, harness.vm.container.stateFlow.value.connection.errorMessage)
            failed.connectionEvents.emit(ConnectionEvent.ConnectionLost)
            harness.settle(250)
            assertEquals(ConnectionStatus.CONNECTED, harness.vm.container.stateFlow.value.connection.connectionStatus)
            assertTrue(uncaught.isEmpty())
        } finally {
            println(
                "paused_restore_transient failed_connects=${failed.connectCalls.get()} " +
                    "recovered_connects=${recovered.connectCalls.get()} failed_connected=${failed.isConnected} " +
                    "uncaught=${uncaught.size} status=${harness.vm.container.stateFlow.value.connection.connectionStatus}",
            )
            harness.retireNativeOwners(harness.engine, failed, recovered)
        }
    }

    @Test
    fun nativePausedRestoreExplicitDisconnectCancelsHeldAckWithoutFaultOrRetry() = runTest {
        val uncaught = ConcurrentLinkedQueue<Throwable>()
        val held = ScriptedProtocolEngine(TransportType.QUIC).apply { mediaReply = CompletableDeferred() }
        val unused = ScriptedProtocolEngine(TransportType.QUIC)
        val harness = newHarness(
            endpointResolver = StaticNativeEndpointResolver,
            native = true,
            config = nativeConfig,
            realTime = true,
            replacementEngine = held,
            secondReplacementEngine = unused,
            onUncaught = { uncaught.add(it) },
        )
        try {
            harness.connectAndPauseNativeScreen()
            harness.engine.connectionEvents.emit(ConnectionEvent.ConnectionLost)
            withContext(Dispatchers.Default) { withTimeout(5_000) { held.mediaEntered.await() } }
            assertTrue(held.isConnected)
            harness.vm.disconnect().join()
            withContext(Dispatchers.Default) {
                withTimeout(5_000) {
                    held.mediaReturned.await() // The actual parked operation was cancelled.
                    while (held.isConnected) delay(10)
                }
            }
            held.mediaReply!!.complete(Result.failure(FailedProtocolOperation("The computer did not confirm the video change")))
            harness.vm.onSessionBackground()
            harness.vm.onSessionForeground()
            harness.settle(250)
            assertEquals(ConnectionStatus.DISCONNECTED, harness.vm.container.stateFlow.value.connection.connectionStatus)
            assertEquals(0, unused.connectCalls.get())
            assertFalse(held.isConnected)
            assertTrue(uncaught.isEmpty(), "Cancellation must propagate rather than become a fault")
            assertEquals(1, harness.sideEffects().count { it == SessionSideEffect.Disconnected })
            assertFalse(harness.sideEffects().any { it is SessionSideEffect.ShowToast })
        } finally {
            harness.retireNativeOwners(harness.engine, held, unused)
        }
    }

    @Test
    fun nativePausedRestoreLateAckCannotStopReplacementConnectionObserver() = runTest {
        val uncaught = ConcurrentLinkedQueue<Throwable>()
        val stale = ScriptedProtocolEngine(TransportType.QUIC).apply { mediaReply = CompletableDeferred() }
        val fresh = ScriptedProtocolEngine(TransportType.QUIC)
        val harness = newHarness(
            endpointResolver = StaticNativeEndpointResolver,
            native = true,
            config = nativeConfig,
            realTime = true,
            replacementEngine = stale,
            secondReplacementEngine = fresh,
            onUncaught = { uncaught.add(it) },
        )
        try {
            harness.connectAndPauseNativeScreen()
            harness.engine.connectionEvents.emit(ConnectionEvent.ConnectionLost)
            withContext(Dispatchers.Default) { withTimeout(5_000) { stale.mediaEntered.await() } }
            harness.vm.retryConnect().join()
            harness.awaitFinalState(5_000) { it.connection.connectionStatus == ConnectionStatus.CONNECTED && fresh.connectCalls.get() == 1 }
            withContext(Dispatchers.Default) {
                withTimeout(5_000) {
                    while (stale.isConnected || fresh.connectionEvents.subscriptionCount.value == 0) delay(10)
                }
            }
            assertTrue(fresh.isConnected)
            val freshDisposals = fresh.disconnectCalls.get()
            stale.mediaReply!!.complete(Result.failure(FailedProtocolOperation("The computer did not confirm the video change")))
            withContext(Dispatchers.Default) { withTimeout(5_000) { stale.mediaReturned.await() } }
            harness.settle(250)
            assertEquals(ConnectionStatus.CONNECTED, harness.vm.container.stateFlow.value.connection.connectionStatus)
            assertEquals(freshDisposals, fresh.disconnectCalls.get(), "Stale ACK may retire only its captured owner")
            assertTrue(fresh.isConnected)
            assertTrue(uncaught.isEmpty())
            // A real event from the new engine must still reach its production observer.
            fresh.connectionEvents.emit(ConnectionEvent.UnrecoverableError(FailedProtocolOperation("Fresh owner terminal witness")))
            harness.awaitFinalState(5_000) { it.connection.connectionStatus == ConnectionStatus.ERROR }
            assertEquals(1, fresh.connectCalls.get())
        } finally {
            harness.retireNativeOwners(harness.engine, stale, fresh)
        }
    }

    @Test
    fun productionKoinSessionFactoriesShareTheAppOwnedReceivedHistoryProvider() = runTest {
        // The real FIR factory/provider stay registered. Only pre-existing fixture collaborators are overridden.
        // Reflection observes the injected identity without adding a production accessor or issuing any native file call.
        val harness = newHarness(useProductionKoinFactory = true)
        var second: SessionViewModel? = null
        try {
            val koin = checkNotNull(harness.productionKoin).koin
            val history = koin.get<ReceivedFilesHistory>()
            assertSame(history, koin.get<ReceivedFilesHistory>(), "The production provider must be a singleton")
            second = koin.get<SessionViewModel>()
            assertNotSame(harness.vm, second, "The production SessionVM registration remains a factory")
            val field = SessionViewModel::class.java.getDeclaredField("persistence").apply { isAccessible = true }
            assertSame(
                history,
                (field.get(harness.vm) as SessionPersistence).receivedFilesHistory,
                "FIR must inject history rather than call a constructor default",
            )
            assertSame(
                history,
                (field.get(second) as SessionPersistence).receivedFilesHistory,
                "A replacement session must share the same app owner",
            )
            harness.vm.close()
            assertTrue(history.entries.value.isEmpty())
        } finally {
            second?.close()
            harness.vm.close()
            harness.close()
        }
    }

    @Test
    fun transientRouteFailureDuringAutomaticRecoveryContinuesToOneReplacementOwner() = runTest {
        val resolutionCalls = AtomicInteger()
        val resolver = object : HostEndpointResolver {
            override suspend fun resolve(hostId: String, profile: ConnectionProfile): Result<ResolvedEndpoint> =
                if (resolutionCalls.incrementAndGet() == 2) {
                    Result.failure(java.net.SocketTimeoutException("Route probe timed out"))
                } else {
                    StaticVncEndpointResolver.resolve(hostId, profile)
                }
        }
        val replacement = ScriptedProtocolEngine()
        val harness = newHarness(endpointResolver = resolver, realTime = true, replacementEngine = replacement)
        try {
            harness.vm.connect(vncHost, vncProfile)
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
            withContext(Dispatchers.Default) {
                withTimeout(5_000) { while (harness.engine.connectionEvents.subscriptionCount.value == 0) delay(10) }
            }
            harness.engine.connectionEvents.emit(ConnectionEvent.ConnectionLost)
            withContext(Dispatchers.Default) {
                withTimeout(5_000) { while (resolutionCalls.get() < 2) delay(10) }
            }
            // The first real policy retry reaches the resolver and times out. Its
            // next 4s backoff must remain live; there is no manual Retry or foreground.
            harness.awaitFinalState(timeoutMs = 10_000) {
                it.connection.connectionStatus == ConnectionStatus.CONNECTED && replacement.connectCalls.get() == 1
            }
            assertEquals(3, resolutionCalls.get(), "Initial route plus failed and recovered policy attempts")
            assertEquals(1, harness.engine.connectCalls.get(), "Failed resolution cannot open another old transport")
            assertEquals(1, replacement.connectCalls.get(), "The recovered route creates one replacement connection")
            assertEquals(null, harness.vm.container.stateFlow.value.connection.errorMessage)
        } finally {
            println(
                "resolver_recovery calls=${resolutionCalls.get()} old_connects=${harness.engine.connectCalls.get()} replacement_connects=${replacement.connectCalls.get()} status=${harness.vm.container.stateFlow.value.connection.connectionStatus}",
            )
            harness.close()
        }
    }

    @Test
    fun typedEngineOpenTransportFailureContinuesToOneReplacementOwner() = runTest {
        assertRecoveryAfterEngineOpenFailure(com.lumina.engine.rust.FfiException("Opaque transport failure", code = "Transport"))
    }

    @Test
    fun plainEngineOpenConnectionFailureContinuesToOneReplacementOwner() = runTest {
        assertRecoveryAfterEngineOpenFailure(com.lumina.engine.rust.FfiException("connection failed", code = "ConnectionFailed"))
    }

    private suspend fun TestScope.assertRecoveryAfterEngineOpenFailure(failure: Throwable) {
        val replacement = ScriptedProtocolEngine()
        val harness = newHarness(connectError = failure, realTime = true, replacementEngine = replacement)
        try {
            harness.vm.connect(vncHost, vncProfile)
            harness.awaitFinalState(timeoutMs = 10_000) {
                it.connection.connectionStatus == ConnectionStatus.CONNECTED && replacement.connectCalls.get() == 1
            }
            assertEquals(1, harness.engine.connectCalls.get())
            assertEquals(1, replacement.connectCalls.get())
            // A failed old engine has no retained lifecycle observer. Its late
            // public event cannot retire the authenticated replacement owner.
            harness.engine.connectionEvents.emit(ConnectionEvent.ConnectionLost)
            harness.settle(250)
            assertEquals(ConnectionStatus.CONNECTED, harness.vm.container.stateFlow.value.connection.connectionStatus)
            assertEquals(1, replacement.connectCalls.get())
            assertEquals(null, harness.vm.container.stateFlow.value.connection.errorMessage)
        } finally {
            println(
                "engine_open_recovery category=${failure.javaClass.simpleName} old_connects=${harness.engine.connectCalls.get()} replacement_connects=${replacement.connectCalls.get()} status=${harness.vm.container.stateFlow.value.connection.connectionStatus}",
            )
            harness.close()
        }
    }

    @Test
    fun terminalResolverOutcomeSurvivesBackgroundBeforeErrorPublication() = runTest {
        assertTerminalOutcomeAtLoggerBoundary(engineFailure = false)
    }

    @Test
    fun terminalEngineOpenOutcomeSurvivesBackgroundBeforeErrorPublication() = runTest {
        assertTerminalOutcomeAtLoggerBoundary(engineFailure = true)
    }

    @Test
    fun disconnectAtTerminalPublicationBoundaryCannotResurrectTheSession() = runTest {
        assertTerminalOutcomeAtLoggerBoundary(engineFailure = false, disconnectAtBoundary = true)
    }

    private suspend fun TestScope.assertTerminalOutcomeAtLoggerBoundary(engineFailure: Boolean, disconnectAtBoundary: Boolean = false) {
        val calls = AtomicInteger()
        val armed = java.util.concurrent.atomic.AtomicBoolean()
        val entered = CompletableDeferred<ConnectionStatus>()
        val queuedLogs = ConcurrentLinkedQueue<Runnable>()
        lateinit var harness: Harness
        val loggerDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                // InteractionLogger's public scope is intentionally separate from
                // the real VM/Orbit scope. No container or reducer is replaced.
                if (armed.compareAndSet(true, false)) {
                    val status = harness.vm.container.stateFlow.value.connection.connectionStatus
                    harness.vm.onSessionBackground()
                    if (disconnectAtBoundary) harness.vm.disconnect()
                    entered.complete(status)
                }
                queuedLogs.add(block)
            }
        }
        val loggerJob = SupervisorJob()
        val loggerScope = CoroutineScope(loggerJob + loggerDispatcher)
        val failure = com.lumina.engine.rust.FfiException("No common video codec", code = "NegotiationFailed")
        val resolver = object : HostEndpointResolver {
            override suspend fun resolve(hostId: String, profile: ConnectionProfile): Result<ResolvedEndpoint> {
                val call = calls.incrementAndGet()
                if (call == 2) {
                    armed.set(true)
                    if (!engineFailure) return Result.failure(failure)
                }
                return StaticVncEndpointResolver.resolve(hostId, profile)
            }
        }
        val replacement = ScriptedProtocolEngine().apply { if (engineFailure) connectError = failure }
        harness = newHarness(endpointResolver = resolver, realTime = true, replacementEngine = replacement, loggerScope = loggerScope)
        try {
            harness.vm.connect(vncHost, vncProfile)
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
            withContext(Dispatchers.Default) {
                withTimeout(5_000) { while (harness.engine.connectionEvents.subscriptionCount.value == 0) delay(10) }
            }
            harness.engine.connectionEvents.emit(ConnectionEvent.ConnectionLost)
            val boundaryStatus = withContext(Dispatchers.Default) { withTimeout(5_000) { entered.await() } }
            assertEquals(ConnectionStatus.CONNECTING, boundaryStatus, "The lifecycle event must precede terminal ERROR publication")
            harness.vm.onSessionForeground()
            if (disconnectAtBoundary) {
                harness.awaitFinalState(timeoutMs = 5_000) { it.connection.connectionStatus == ConnectionStatus.DISCONNECTED }
            } else {
                val error = harness.awaitFinalState(timeoutMs = 5_000) { it.connection.connectionStatus == ConnectionStatus.ERROR }
                assertEquals(verbatim("No common video codec"), error.connection.errorMessage)
            }
            harness.settle(2_500)
            assertEquals(2, calls.get(), "A terminal outcome cannot re-arm the previous interrupted-session reason")
            assertEquals(if (engineFailure) 1 else 0, replacement.connectCalls.get())
            assertEquals(
                if (disconnectAtBoundary) ConnectionStatus.DISCONNECTED else ConnectionStatus.ERROR,
                harness.vm.container.stateFlow.value.connection.connectionStatus,
            )
        } finally {
            println(
                "terminal_background_boundary engine_failure=$engineFailure disconnect=$disconnectAtBoundary " +
                    "calls=${calls.get()} replacement_connects=${replacement.connectCalls.get()} " +
                    "status=${harness.vm.container.stateFlow.value.connection.connectionStatus}",
            )
            harness.close()
            armed.set(false)
            loggerJob.cancel()
            while (true) (queuedLogs.poll() ?: break).run()
            withContext(Dispatchers.Default) { withTimeout(5_000) { loggerJob.join() } }
        }
    }

    @Test
    fun typedDirectRouteUnavailabilityContinuesAutomaticRecovery() = runTest {
        assertRecoveryAfterTypedRouteFailure(com.lumina.connectivity.resolver.RouteResolutionFailure.DIRECT_ENDPOINT_UNAVAILABLE)
    }

    @Test
    fun typedTailnetRouteUnavailabilityContinuesAutomaticRecovery() = runTest {
        assertRecoveryAfterTypedRouteFailure(com.lumina.connectivity.resolver.RouteResolutionFailure.TAILSCALE_PEER_UNAVAILABLE)
    }

    private suspend fun TestScope.assertRecoveryAfterTypedRouteFailure(failure: com.lumina.connectivity.resolver.RouteResolutionFailure) {
        val calls = AtomicInteger()
        val resolver = object : HostEndpointResolver {
            override suspend fun resolve(hostId: String, profile: ConnectionProfile): Result<ResolvedEndpoint> =
                if (calls.incrementAndGet() == 2) {
                    Result.failure(routeFailure(failure))
                } else {
                    StaticVncEndpointResolver.resolve(hostId, profile)
                }
        }
        val replacement = ScriptedProtocolEngine()
        val harness = newHarness(endpointResolver = resolver, realTime = true, replacementEngine = replacement)
        try {
            harness.vm.connect(vncHost, vncProfile)
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
            withContext(Dispatchers.Default) {
                withTimeout(5_000) { while (harness.engine.connectionEvents.subscriptionCount.value == 0) delay(10) }
            }
            harness.engine.connectionEvents.emit(ConnectionEvent.ConnectionLost)
            withContext(Dispatchers.Default) {
                withTimeout(5_000) { while (calls.get() < 2) delay(10) }
            }
            harness.awaitFinalState(timeoutMs = 10_000) {
                it.connection.connectionStatus == ConnectionStatus.CONNECTED && replacement.connectCalls.get() == 1
            }
            assertEquals(3, calls.get())
            assertEquals(1, harness.engine.connectCalls.get())
            assertEquals(1, replacement.connectCalls.get())
            assertEquals(null, harness.vm.container.stateFlow.value.connection.errorMessage)
        } finally {
            println(
                "typed_resolver_recovery kind=$failure calls=${calls.get()} replacement_connects=${replacement.connectCalls.get()} status=${harness.vm.container.stateFlow.value.connection.connectionStatus}",
            )
            harness.close()
        }
    }

    @Test
    fun terminalPreTransportFailuresRetireTheOldRecoveryReasonBeforeForeground() = runTest {
        val runtimeMismatch = kotlin.test.assertFailsWith<com.lumina.engine.runtime.RuntimeIdentityGateException> {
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
        // Route diagnostics are the exact production Tailscale guidance. Each
        // error crosses the real UseCase resolver.getOrThrow and VM catch boundary.
        val cases = listOf(
            com.lumina.engine.rust.FfiException("connection failed", code = "AuthFailed"),
            com.lumina.engine.rust.FfiException("No common video codec", code = "NegotiationFailed"),
            IllegalStateException("Endpoint identity verification failed for $vncHost"),
            routeFailure(com.lumina.connectivity.resolver.RouteResolutionFailure.DIRECT_ROUTE_DISABLED),
            routeFailure(com.lumina.connectivity.resolver.RouteResolutionFailure.TAILSCALE_PEER_UNAVAILABLE, signedOutTailnetGuidance),
            routeFailure(com.lumina.connectivity.resolver.RouteResolutionFailure.TAILSCALE_PEER_UNAVAILABLE, wrongTailnetGuidance),
            runtimeMismatch,
        )
        for (failure in cases) {
            val calls = AtomicInteger()
            val resolver = object : HostEndpointResolver {
                override suspend fun resolve(hostId: String, profile: ConnectionProfile): Result<ResolvedEndpoint> =
                    if (calls.incrementAndGet() == 1) StaticVncEndpointResolver.resolve(hostId, profile) else Result.failure(failure)
            }
            val replacement = ScriptedProtocolEngine()
            val harness = newHarness(endpointResolver = resolver, realTime = true, replacementEngine = replacement)
            try {
                harness.vm.connect(vncHost, vncProfile)
                harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
                withContext(Dispatchers.Default) {
                    withTimeout(5_000) { while (harness.engine.connectionEvents.subscriptionCount.value == 0) delay(10) }
                }
                harness.engine.connectionEvents.emit(ConnectionEvent.ConnectionLost)
                withContext(Dispatchers.Default) { withTimeout(5_000) { while (calls.get() < 2) delay(10) } }
                harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.ERROR }
                (failure as? com.lumina.connectivity.resolver.RouteResolutionException)?.detail?.let { guidance ->
                    assertEquals(connectionErrorText(guidance), harness.vm.container.stateFlow.value.connection.errorMessage)
                }
                harness.vm.onSessionBackground()
                harness.vm.onSessionForeground()
                harness.settle(2_500)
                assertEquals(2, calls.get(), "Terminal failure cannot reuse the prior interrupted-session retry reason")
                assertEquals(0, replacement.connectCalls.get())
                assertEquals(ConnectionStatus.ERROR, harness.vm.container.stateFlow.value.connection.connectionStatus)
            } finally {
                println(
                    "terminal_resolver_recovery category=${failure.javaClass.simpleName} calls=${calls.get()} replacement_connects=${replacement.connectCalls.get()}",
                )
                harness.close()
            }
        }
    }

    @Test
    fun expiredInvitationDoesNotStartPreTransportAutomaticRecovery() = runTest {
        assertInitialUseCaseFailureDoesNotRetry(vncProfile.copy(pairingExpiresAtEpochMs = 1), LuminaConfig(), 0)
    }

    @Test
    fun unconfirmedBrowserAuthorityDoesNotStartPreTransportAutomaticRecovery() = runTest {
        val profile = ConnectionProfile(
            id = "browser_unconfirmed",
            name = "Unconfirmed screen",
            hostId = "browser_unconfirmed",
            directP2P = false,
            preferredTransportOverride = com.lumina.domain.model.TransportPreference.WEBRTC,
            relayUrl = "https://relay.example.test",
            relayDeviceId = "123456789",
            browserScreen = com.lumina.domain.model.BrowserScreenRoute(
                "https://screen.example.test",
                "https://relay.example.test",
                "123456789",
                "123456",
            ),
        )
        assertInitialUseCaseFailureDoesNotRetry(profile, LuminaConfig(), 0)
    }

    @Test
    fun unpairedNearbyComputerOffersOwnerApprovalBeforeAnyTransportOrAutomaticRecovery() = runTest {
        val hostId = "cert_new_nearby"
        val defaults = LuminaConfig()
        val config = defaults.copy(
            connectivity = defaults.connectivity.copy(
                relayUrl = "http://127.0.0.1:8080",
                tailscaleEnabled = false,
                preconnectHosts = listOf("cert_previous@192.0.2.205:4434"),
            ),
            security = defaults.security.copy(pairingCertificates = mapOf("cert_previous" to "previous-identity")),
        )
        val repository = FakeConfigRepository(config)
        val registry = com.lumina.connectivity.registry.HostRegistry().apply {
            upsert(
                com.lumina.connectivity.registry.RegisteredHost(
                    hostId,
                    "Omarchy",
                    "192.0.2.169",
                    4435,
                    com.lumina.domain.model.Platform.LINUX,
                    ConnectivityPath.MDNS,
                    routeState = com.lumina.connectivity.registry.HostRouteState.observed(
                        com.lumina.connectivity.registry.PresenceSource.MDNS,
                    ),
                ),
            )
        }
        val probeCalls = AtomicInteger()
        val resolver = com.lumina.connectivity.resolver.DefaultHostEndpointResolver(
            repository,
            registry,
            com.lumina.connectivity.relay.KtorRelayDeviceRegistry(repository),
            com.lumina.connectivity.tailscale.TailscaleProbe(),
            com.lumina.connectivity.wireguard.WireGuardProbe(),
            com.lumina.connectivity.resolver.EndpointCandidateConnector { _, _ ->
                probeCalls.incrementAndGet()
                error("A TCP probe cannot replace owner approval for a new native computer")
            },
        )
        val harness = newHarness(endpointResolver = resolver, realTime = true, config = config, native = true)
        try {
            harness.vm.connect(hostId, ConnectionProfile(id = hostId, name = "Omarchy", hostId = hostId))
            val state = harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.ERROR }
            assertEquals(NOT_PAIRED_TEXT, state.connection.errorMessage)
            assertTrue(harness.vm.canAskToConnect, "The discovered endpoint must offer the owner approval action")
            assertEquals("192.0.2.169:4435", state.connection.resolvedEndpoint)
            assertEquals(ConnectivityPath.MDNS, state.connection.connectionPath)
            assertEquals(0, probeCalls.get())
            assertEquals(0, harness.engine.connectCalls.get(), "Discovery is not authorization to open a remote session")
            harness.vm.onSessionBackground()
            harness.vm.onSessionForeground()
            harness.settle(2_500)
            assertEquals(NOT_PAIRED_TEXT, harness.vm.container.stateFlow.value.connection.errorMessage)
            assertEquals(0, probeCalls.get(), "Returning to the app cannot consume a retry budget before pairing")
            assertEquals(0, harness.engine.connectCalls.get())
        } finally {
            harness.close()
        }
    }

    @Test
    fun missingIndependentRelayPairingDoesNotStartPreTransportAutomaticRecovery() = runTest {
        val profile = ConnectionProfile(
            id = "unpaired_relay",
            name = "Unpaired computer",
            hostId = "123456789",
            directP2P = false,
            preferredTransportOverride = com.lumina.domain.model.TransportPreference.WEBRTC,
            relayUrl = "https://relay.example.test",
        )
        assertInitialUseCaseFailureDoesNotRetry(
            profile,
            LuminaConfig(),
            1,
            ResolvedEndpoint(
                hostAddress = null,
                relayEndpoint = "https://relay.example.test",
                relaySessionId = "test-route",
                relayToken = "test-routing-token",
                path = ConnectivityPath.RELAY,
            ),
        )
    }

    @Test
    fun untrustedHostDoesNotStartPreTransportAutomaticRecovery() = runTest {
        val defaults = LuminaConfig()
        assertInitialUseCaseFailureDoesNotRetry(
            vncProfile,
            defaults.copy(security = defaults.security.copy(trustedHosts = listOf("another-host"))),
            0,
        )
    }

    @Test
    fun nativeCertificateMismatchDoesNotStartPreTransportAutomaticRecovery() = runTest {
        // Read only the tracked public DER. The actual native fingerprint function
        // is used, but no viewer, callback, media worker or remote socket is opened.
        val certificate = generateSequence(java.nio.file.Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
            .map { it.resolve("shared/engine/src/androidMain/assets/host-cert.der") }
            .firstOrNull { Files.isRegularFile(it) } ?: error("Tracked public DER fixture is unavailable")
        com.lumina.engine.rust.NativeLibraryLoader.ensureLoaded()
        val actualFingerprint = RustEngineBridge().certFingerprint(certificate.toString())
        val wrongFingerprint = "0".repeat(64)
        assertTrue(actualFingerprint != wrongFingerprint, "Native fixture must have a distinct actual fingerprint")
        val profile = ConnectionProfile(
            id = "pin_fixture",
            name = "Pinned fixture",
            hostId = "cert_pin_fixture",
            preferredTransportOverride = com.lumina.domain.model.TransportPreference.QUIC,
        )
        val defaults = LuminaConfig()
        val config = defaults.copy(
            viewer = defaults.viewer.copy(hostCertPath = certificate.toString()),
            security = defaults.security.copy(trustedCertFingerprints = mapOf(profile.hostId to wrongFingerprint)),
        )
        assertInitialUseCaseFailureDoesNotRetry(
            profile,
            config,
            1,
            ResolvedEndpoint(hostAddress = "127.0.0.1:4435", path = ConnectivityPath.MANUAL),
            "Host certificate fingerprint mismatch.",
        )
    }

    private suspend fun TestScope.assertInitialUseCaseFailureDoesNotRetry(
        profile: ConnectionProfile,
        config: LuminaConfig,
        expectedResolutionCalls: Int,
        resolved: ResolvedEndpoint = ResolvedEndpoint(hostAddress = "vnc://box.local:5900", path = ConnectivityPath.MANUAL),
        expectedMessage: String? = null,
    ) {
        val calls = AtomicInteger()
        val resolver = object : HostEndpointResolver {
            override suspend fun resolve(hostId: String, profile: ConnectionProfile): Result<ResolvedEndpoint> {
                calls.incrementAndGet()
                return Result.success(resolved)
            }
        }
        val harness = newHarness(endpointResolver = resolver, realTime = true, config = config)
        try {
            harness.vm.connect(profile.hostId, profile)
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.ERROR }
            expectedMessage?.let { assertEquals(connectionErrorText(it), harness.vm.container.stateFlow.value.connection.errorMessage) }
            harness.vm.onSessionBackground()
            harness.vm.onSessionForeground()
            harness.settle(2_500) // Beyond the unchanged first 2s retry slot.
            assertEquals(expectedResolutionCalls, calls.get())
            assertEquals(0, harness.engine.connectCalls.get(), "Validation failure cannot open a transport")
            assertEquals(ConnectionStatus.ERROR, harness.vm.container.stateFlow.value.connection.connectionStatus)
        } finally {
            println(
                "validation_resolver_recovery calls=${calls.get()} engine_connects=${harness.engine.connectCalls.get()} status=${harness.vm.container.stateFlow.value.connection.connectionStatus}",
            )
            harness.close()
        }
    }

    private val signedOutTailnetGuidance = "Tailscale is signed out on this device — sign in and connect to this computer’s network."
    private val wrongTailnetGuidance =
        "This computer isn’t in the Tailscale network this device is connected to — " +
            "switch to the right tailnet and try again."

    private fun routeFailure(failure: com.lumina.connectivity.resolver.RouteResolutionFailure, detail: String? = null) =
        com.lumina.connectivity.resolver.RouteResolutionException(
            hostId = vncHost,
            failure = failure,
            state = com.lumina.connectivity.registry.HostRouteState(
                endpointAvailability = com.lumina.connectivity.registry.EndpointAvailability.NONE,
                presenceSource = com.lumina.connectivity.registry.PresenceSource.NONE,
                presence = com.lumina.connectivity.registry.PresenceState.UNKNOWN,
                recovery = com.lumina.connectivity.registry.RecoveryState.RETRY_ROUTE,
            ),
            detail = detail,
        )

    @Test
    fun ownedLossWithAutomaticReconnectDisabledOffersManualRetry() = runTest {
        val harness = newHarness(
            realTime = true,
            config = LuminaConfig().let { it.copy(app = it.app.copy(autoReconnectSessions = false)) },
        )
        try {
            harness.vm.connect(vncHost, vncProfile)
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
            withContext(Dispatchers.Default) {
                withTimeout(5_000) { while (harness.engine.connectionEvents.subscriptionCount.value == 0) delay(10) }
            }
            harness.engine.connectionEvents.emit(ConnectionEvent.ConnectionLost)
            harness.awaitFinalState { it.connection.connectionStatus != ConnectionStatus.CONNECTED }
            harness.settle(100)
            val interrupted = harness.vm.container.stateFlow.value
            assertEquals(
                ConnectionStatus.ERROR,
                interrupted.connection.connectionStatus,
                "Disabled recovery cannot keep a reconnect spinner",
            )
            assertText(Res.string.msg_conn_interrupted_check, interrupted.connection.errorMessage)
            harness.vm.onSessionBackground()
            harness.vm.onSessionForeground()
            harness.settle(2_500)
            assertEquals(1, harness.engine.connectCalls.get(), "Neither backoff nor foreground may open an automatic transport")
            assertEquals(ConnectionStatus.ERROR, harness.vm.container.stateFlow.value.connection.connectionStatus)
            harness.vm.retryConnect().join()
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
            assertEquals(2, harness.engine.connectCalls.get(), "The manual retry owns a fresh attempt")
        } finally {
            harness.close()
        }
    }

    @Test
    fun visibleFinderReloadsThroughReplacementOwnerAfterReconnect() = runTest {
        val replacement = ScriptedProtocolEngine(TransportType.QUIC)
        val harness = newHarness(
            native = true,
            config = nativeConfig,
            endpointResolver = StaticNativeEndpointResolver,
            realTime = true,
            replacementEngine = replacement,
        )
        val oldReply = CompletableDeferred<Result<RemoteDirectoryListing>>()
        try {
            harness.vm.connect(nativeHost, nativeProfile)
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
            harness.engine.directoryReply = oldReply
            val pending = harness.vm.openRemoteFinder()
            withContext(Dispatchers.Default) {
                withTimeout(5_000) { while (harness.engine.directoryCalls.isEmpty()) delay(10) }
            }
            assertTrue(harness.vm.container.stateFlow.value.transfers.finderLoading)
            harness.vm.retryConnect().join()
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
            harness.settle(100)
            assertEquals(
                listOf(""),
                replacement.directoryCalls.toList(),
                "Reconnect must reload the visible finder through its current owner",
            )
            harness.awaitFinalState { !it.transfers.finderLoading && it.transfers.finderListing?.currentPath == "/current" }
            oldReply.complete(Result.success(RemoteDirectoryListing(currentPath = "/retired")))
            pending.join()
            assertEquals("/current", harness.vm.container.stateFlow.value.transfers.finderListing?.currentPath)
            assertFalse(harness.vm.container.stateFlow.value.transfers.finderLoading)
        } finally {
            oldReply.complete(Result.success(RemoteDirectoryListing(currentPath = "/retired")))
            harness.close()
        }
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
                it.connection.connectionStatus == ConnectionStatus.ERROR || uncaught.isNotEmpty()
            }
            withContext(Dispatchers.Default) { withTimeout(5_000) { connect.join() } }
            assertEquals(
                ConnectionStatus.ERROR,
                state.connection.connectionStatus,
                "An invalid probe cannot leave Connecting: ${uncaught.map { it::class.simpleName }}",
            )
            assertEquals(connectionErrorText(ConnectionErrorMessages.GENERIC), state.connection.errorMessage)
            assertEquals(1, resolveCalls.get(), "A failed optional Sunshine probe must reach the owned native resolution boundary")
            assertTrue(uncaught.isEmpty(), "No ordinary endpoint error may escape the connection intent")
            assertEquals(0, harness.engine.connectCalls.get())
            harness.vm.disconnect()
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.DISCONNECTED }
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
            val state = harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.ERROR }
            assertEquals(connectionErrorText(ConnectionErrorMessages.GENERIC), state.connection.errorMessage)
            assertFalse(state.connection.errorMessage.describe().contains("fixture-private-key"))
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
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.DISCONNECTED }
            release.complete(Unit)
            harness.advanceVirtualTime(120_000)
            harness.settle(250)
            val state = harness.vm.container.stateFlow.value
            assertEquals(ConnectionStatus.DISCONNECTED, state.connection.connectionStatus)
            assertEquals(null, state.connection.errorMessage, "Owned cancellation is not an ordinary connection failure")
            assertEquals(0, returned.get(), "The suspended resolver must observe cancellation before returning")
            assertEquals(0, harness.engine.connectCalls.get())
            assertTrue(uncaught.isEmpty())
            assertTrue(harness.sideEffects().none { it is SessionSideEffect.ShowToast })
        } finally {
            harness.close()
        }
    }

    @Test
    fun authenticatedCursorModeIsPublishedAndClearedBeforeAReplacementConnect() = runTest {
        val harness = newHarness(native = true, config = nativeConfig, endpointResolver = StaticNativeEndpointResolver, realTime = true)
        try {
            harness.engine.cursorPresentation = com.lumina.engine.protocol.CursorPresentation.Embedded
            harness.vm.connect(nativeHost, nativeProfile)
            val connected = harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
            assertEquals(com.lumina.engine.protocol.CursorPresentation.Embedded, connected.video.cursorPresentation)
            harness.vm.disconnect().join()
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.DISCONNECTED }
            harness.engine.cursorPresentation = com.lumina.engine.protocol.CursorPresentation.Unspecified
            harness.armConnectGate()
            harness.vm.retryConnect()
            val waiting = harness.awaitFinalState { harness.engine.parked.get() == 1 }
            assertEquals(com.lumina.engine.protocol.CursorPresentation.Unspecified, waiting.video.cursorPresentation)
            harness.releaseParkedConnect()
            val replacement = harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
            assertEquals(com.lumina.engine.protocol.CursorPresentation.Unspecified, replacement.video.cursorPresentation)
        } finally {
            harness.close()
        }
    }

    @Test
    fun polledAsynchronousActionFailureIsShownOnceForTheAcceptedAction() = runTest {
        val harness = newHarness(native = true, config = nativeConfig, endpointResolver = StaticNativeEndpointResolver, realTime = true)
        try {
            harness.vm.connect(nativeHost, nativeProfile)
            harness.awaitFinalState {
                it.connection.connectionStatus == ConnectionStatus.CONNECTED &&
                    it.companion.companionSnapshot != null &&
                    !it.companion.companionLoading
            }
            harness.vm.invokeDesktopAction(DesktopCompanionAction("menu_action", "launch:fixture")).join()
            val accepted = harness.engine.desktopActions.single()
            assertFalse(accepted.actionId.isNullOrBlank())
            assertTrue(harness.vm.container.stateFlow.value.companion.companionFeedback?.dismissMenu == true)
            harness.engine.companionSnapshot = harness.engine.companionSnapshot.copy(
                operation = DesktopCompanionOperation("Launch app", "failed", "operation exited with status 7", accepted.actionId),
            )
            harness.vm.refreshDesktopCompanion().join()
            assertTrue(harness.vm.container.stateFlow.value.companion.companionFeedback?.failed == true)
            harness.awaitFinalState(timeoutMs = 10_000) { it.companion.companionFeedback == null }
            harness.vm.refreshDesktopCompanion().join()
            assertEquals(
                null,
                harness.vm.container.stateFlow.value.companion.companionFeedback,
                "Repeated polling must not resurrect an automatically dismissed failure",
            )
            assertEquals(ConnectionStatus.CONNECTED, harness.vm.container.stateFlow.value.connection.connectionStatus)
        } finally {
            harness.close()
        }
    }

    @Test
    fun polledLaunchSuccessDoesNotResurrectDismissedAcceptanceButThemeCompletionIsShown() = runTest {
        val harness = newHarness(native = true, config = nativeConfig, endpointResolver = StaticNativeEndpointResolver, realTime = true)
        try {
            harness.vm.connect(nativeHost, nativeProfile)
            harness.awaitFinalState {
                it.connection.connectionStatus == ConnectionStatus.CONNECTED &&
                    it.companion.companionSnapshot != null &&
                    !it.companion.companionLoading
            }
            harness.vm.invokeDesktopAction(DesktopCompanionAction("menu_action", "launch:fixture")).join()
            val launch = harness.engine.desktopActions.last()
            assertTrue(harness.vm.container.stateFlow.value.companion.companionFeedback?.dismissMenu == true)
            harness.vm.dismissDesktopActionFeedback()
            harness.awaitFinalState { it.companion.companionFeedback == null }
            harness.engine.companionSnapshot = harness.engine.companionSnapshot.copy(
                operation = DesktopCompanionOperation("Launch app", "succeeded", actionId = launch.actionId),
            )
            harness.vm.refreshDesktopCompanion().join()
            assertEquals(
                null,
                harness.vm.container.stateFlow.value.companion.companionFeedback,
                "Successful process exit must not repeat an already accepted launch",
            )

            harness.vm.invokeDesktopAction(DesktopCompanionAction("theme", "fixture")).join()
            val theme = harness.engine.desktopActions.last()
            val started = harness.vm.container.stateFlow.value.companion.companionFeedback
            assertNotNull(started)
            harness.engine.companionSnapshot = harness.engine.companionSnapshot.copy(
                operation = DesktopCompanionOperation("Theme", "succeeded", actionId = theme.actionId),
            )
            harness.vm.refreshDesktopCompanion().join()
            val completed = harness.vm.container.stateFlow.value.companion.companionFeedback
            assertNotNull(completed)
            assertNotEquals(started, completed, "Theme completion provides new information after the initial progress")
            assertFalse(completed.failed)
        } finally {
            harness.close()
        }
    }

    @Test
    fun lateOperationFromAnOlderActionCannotReplaceNewerFeedback() = runTest {
        val harness = newHarness(native = true, config = nativeConfig, endpointResolver = StaticNativeEndpointResolver, realTime = true)
        try {
            harness.vm.connect(nativeHost, nativeProfile)
            harness.awaitFinalState {
                it.connection.connectionStatus == ConnectionStatus.CONNECTED &&
                    it.companion.companionSnapshot != null &&
                    !it.companion.companionLoading
            }
            harness.vm.invokeDesktopAction(DesktopCompanionAction("theme", "first")).join()
            val older = harness.engine.desktopActions.single()
            harness.vm.invokeDesktopAction(DesktopCompanionAction("theme", "second")).join()
            val current = harness.engine.desktopActions.last()
            val feedback = harness.vm.container.stateFlow.value.companion.companionFeedback
            harness.engine.companionSnapshot = harness.engine.companionSnapshot.copy(
                operation = DesktopCompanionOperation("Theme", "failed", actionId = older.actionId),
            )
            harness.vm.refreshDesktopCompanion().join()
            assertEquals(feedback, harness.vm.container.stateFlow.value.companion.companionFeedback)
            harness.engine.companionSnapshot = harness.engine.companionSnapshot.copy(
                operation = DesktopCompanionOperation("Theme", "failed", actionId = current.actionId),
            )
            harness.vm.refreshDesktopCompanion().join()
            assertTrue(harness.vm.container.stateFlow.value.companion.companionFeedback?.failed == true)
        } finally {
            harness.close()
        }
    }

    @Test
    fun oldSessionOperationCannotReportFailureAfterReconnectOnTheSameEngine() = runTest {
        val harness = newHarness(native = true, config = nativeConfig, endpointResolver = StaticNativeEndpointResolver, realTime = true)
        try {
            harness.vm.connect(nativeHost, nativeProfile)
            harness.awaitFinalState {
                it.connection.connectionStatus == ConnectionStatus.CONNECTED &&
                    it.companion.companionSnapshot != null &&
                    !it.companion.companionLoading
            }
            harness.vm.invokeDesktopAction(DesktopCompanionAction("theme", "fixture")).join()
            val accepted = harness.engine.desktopActions.single()
            harness.vm.disconnect().join()
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.DISCONNECTED }
            harness.engine.companionSnapshot = harness.engine.companionSnapshot.copy(
                operation = DesktopCompanionOperation("Theme", "failed", actionId = accepted.actionId),
            )
            harness.vm.retryConnect()
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED && !it.companion.companionLoading }
            harness.vm.refreshDesktopCompanion().join()
            assertFalse(harness.vm.container.stateFlow.value.companion.companionFeedback?.failed == true)
        } finally {
            harness.close()
        }
    }

    @Test
    fun failedRecentConnectionSaveDoesNotStrandTheConnectedEngineOrFrameObserver() = runTest {
        val uncaught = ConcurrentLinkedQueue<Throwable>()
        val memory = FakeConfigRepository(LuminaConfig())
        val saveAttempts = AtomicInteger()
        val repository = object : ConfigRepository by memory {
            override suspend fun updateConfig(transform: (LuminaConfig) -> LuminaConfig) {
                val updated = transform(memory.getConfig())
                if (updated.viewer.lastConnectedHostId == vncHost) {
                    saveAttempts.incrementAndGet()
                    throw IllegalStateException("fixture persistence unavailable")
                }
                memory.updateConfig { updated }
            }
        }
        val harness = newHarness(configOverride = repository, onUncaught = { uncaught.add(it) })
        try {
            harness.vm.connect(vncHost, vncProfile)
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED || uncaught.isNotEmpty() }
            assertTrue(uncaught.isEmpty(), "Optional history must not escape the connection intent")
            assertEquals(ConnectionStatus.CONNECTED, harness.vm.container.stateFlow.value.connection.connectionStatus)
            assertEquals(1, saveAttempts.get())
            val frame = VideoFrame(2, 2, 1, ByteArray(16), 8)
            harness.engine.frames.value = frame
            harness.awaitFinalState { harness.vm.frameFlow.value === frame }
            assertTrue(harness.engine.isConnected)
            assertEquals(0, harness.engine.disconnectCalls.get())
        } finally {
            harness.close()
        }
    }

    @Test
    fun disconnectDuringPasswordNegotiationRetiresBothCredentialPrompts() = runTest {
        val profiles = listOf(
            vncProfile.copy(vncAuthMode = VncAuthMode.VNC_PASSWORD),
            ConnectionProfile(id = "rdp_box", name = "Box", hostId = "rdp://box.local:3389", preferredTransport = TransportType.RDP),
        )
        for (profile in profiles) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val resolver = object : HostEndpointResolver {
                override suspend fun resolve(hostId: String, profile: ConnectionProfile): Result<ResolvedEndpoint> {
                    entered.complete(Unit)
                    release.await()
                    return Result.success(ResolvedEndpoint(hostAddress = hostId, path = ConnectivityPath.MANUAL))
                }
            }
            val harness = newHarness(endpointResolver = resolver, realTime = true)
            try {
                harness.vm.connect(profile.hostId, profile).join()
                val submission = if (profile.preferredTransport == TransportType.RDP) {
                    assertNotNull(harness.vm.container.stateFlow.value.connection.pendingRdpAuth)
                    harness.vm.submitRdpPassword("test-password", "viewer", null)
                } else {
                    assertNotNull(harness.vm.container.stateFlow.value.connection.pendingVncAuth)
                    harness.vm.submitVncPassword("test-password", null)
                }
                harness.awaitFinalState { entered.isCompleted }
                harness.vm.disconnect().join()
                release.complete(Unit)
                submission.join()
                assertTrue(submission.isCancelled)
                assertEquals(ConnectionStatus.DISCONNECTED, harness.vm.container.stateFlow.value.connection.connectionStatus)
                assertEquals(0, harness.engine.connectCalls.get())
            } finally {
                release.complete(Unit)
                harness.close()
            }
        }
    }

    @Test
    fun disconnectWhileSavingRecentConnectionCancelsTheOwnerWithoutPublishingConnected() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val memory = FakeConfigRepository(LuminaConfig())
        val uncaught = ConcurrentLinkedQueue<Throwable>()
        val repository = object : ConfigRepository by memory {
            override suspend fun updateConfig(transform: (LuminaConfig) -> LuminaConfig) {
                val updated = transform(memory.getConfig())
                if (updated.viewer.lastConnectedHostId == vncHost) {
                    entered.complete(Unit)
                    release.await()
                }
                memory.updateConfig { updated }
            }
        }
        val harness = newHarness(configOverride = repository, onUncaught = { uncaught.add(it) }, realTime = true)
        try {
            harness.vm.connect(vncHost, vncProfile)
            harness.awaitFinalState { entered.isCompleted }
            harness.vm.disconnect().join()
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.DISCONNECTED }
            release.complete(Unit)
            harness.settle(100)
            assertEquals(ConnectionStatus.DISCONNECTED, harness.vm.container.stateFlow.value.connection.connectionStatus)
            assertEquals(null, harness.vm.frameFlow.value)
            assertEquals(null, memory.getConfig().viewer.lastConnectedHostId)
            assertTrue(uncaught.isEmpty(), "Cancellation must not become an ordinary connection error")
            assertTrue(harness.sideEffects().none { it is SessionSideEffect.ShowToast })
        } finally {
            release.complete(Unit)
            harness.close()
        }
    }

    @Test
    fun diagnosticsUseTheAuthenticatedEndpointInsteadOfTheRequestedAddress() = runTest {
        val harness = newHarness()
        try {
            harness.engine.actualEndpoint = "192.168.18.205:5900"
            harness.vm.connect(vncHost, vncProfile)
            val connected = harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
            assertEquals("192.168.18.205:5900", connected.connection.resolvedEndpoint)
            assertEquals(ConnectivityPath.MANUAL, connected.connection.connectionPath)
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
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED && it.connection.sunshineOnly }

            harness.vm.disconnect()
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.DISCONNECTED }
            harness.vm.connect(vncHost, vncProfile)
            val connected = harness.awaitFinalState {
                it.connection.hostId == vncHost && it.connection.connectionStatus == ConnectionStatus.CONNECTED
            }
            assertEquals(false, connected.connection.sunshineOnly, "The previous computer must not hide this session’s controls")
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
            val failed = harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.ERROR }
            assertEquals(com.lumina.ui.text.verbatim(requireNotNull(mismatch.message)), failed.connection.errorMessage)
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
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.DISCONNECTED }

            // Far past every backoff slot: nothing may resurrect the session —
            // not the cancelled chain, not a queued completing intent.
            harness.settle(300)
            harness.advanceVirtualTime(120_000)
            harness.settle(300)

            assertEquals(ConnectionStatus.DISCONNECTED, vm.container.stateFlow.value.connection.connectionStatus)
            assertEquals(1, harness.engine.connectCalls.get(), "The cancelled chain must not reconnect")
            assertEquals(1, harness.sideEffects().count { it == SessionSideEffect.Disconnected })
        } finally {
            harness.close()
        }
    }

    @Test
    fun backgroundSuspendsNativeRetryAndForegroundResumesOnce() = runTest {
        val harness = newHarness(connectError = transientFailure, realTime = true)
        try {
            harness.vm.connect(vncHost, vncProfile)
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.RECONNECTING }
            harness.vm.onSessionBackground()
            harness.settle(2_500)
            assertEquals(1, harness.engine.connectCalls.get(), "Background must not consume another connection attempt")
            harness.engine.connectError = null
            harness.vm.onSessionForeground()
            harness.vm.onSessionForeground()
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
            assertEquals(2, harness.engine.connectCalls.get(), "Foreground resumes the current session once")
            assertEquals(null, harness.vm.container.stateFlow.value.connection.errorMessage)
        } finally {
            harness.close()
        }
    }

    @Test
    fun foregroundAfterBackgroundExitCannotResurrectNativeSession() = runTest {
        val harness = newHarness(connectError = transientFailure, realTime = true)
        try {
            harness.vm.connect(vncHost, vncProfile)
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.RECONNECTING }
            harness.vm.onSessionBackground()
            harness.vm.disconnect()
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.DISCONNECTED }
            harness.engine.connectError = null
            harness.vm.onSessionForeground()
            harness.vm.onSessionForeground()
            harness.settle(2_500)
            assertEquals(ConnectionStatus.DISCONNECTED, harness.vm.container.stateFlow.value.connection.connectionStatus)
            assertEquals(1, harness.engine.connectCalls.get())
            assertEquals(1, harness.sideEffects().count { it == SessionSideEffect.Disconnected })
        } finally {
            harness.close()
        }
    }

    @Test
    fun backgroundRetiresAParkedAutomaticConnectBeforeForegroundRecovery() = runTest {
        val harness = newHarness(connectError = transientFailure, realTime = true)
        try {
            harness.vm.connect(vncHost, vncProfile)
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.RECONNECTING }
            harness.armConnectGate()
            withContext(Dispatchers.Default) {
                withTimeout(5_000) { while (harness.engine.parked.get() == 0) delay(10) }
            }
            harness.vm.onSessionBackground()
            withContext(Dispatchers.Default) {
                withTimeout(5_000) { while (harness.engine.parked.get() != 0) delay(10) }
            }
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.RECONNECTING }
            assertEquals(1, harness.engine.connectCalls.get(), "The cancelled open cannot publish a connection")
            harness.engine.connectError = null
            harness.vm.onSessionForeground()
            harness.releaseParkedConnect()
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
            assertEquals(2, harness.engine.connectCalls.get())
        } finally {
            harness.close()
        }
    }

    @Test
    fun backgroundReleasesHeldKeysAndRejectsNewKeysUntilForeground() = runTest {
        val harness = newHarness(realTime = true)
        try {
            harness.vm.connect(vncHost, vncProfile)
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
            harness.vm.sendRemoteKeyDown(65).join()
            harness.vm.onSessionBackground()
            withContext(Dispatchers.Default) {
                withTimeout(5_000) {
                    while (harness.engine.inputEvents.none { it is InputEvent.Key && it.keyCode == 65 && !it.pressed }) delay(10)
                }
            }
            harness.vm.sendRemoteKeyDown(66).join()
            harness.vm.pollRemoteKeyRepeat(Long.MAX_VALUE).join()
            assertFalse(harness.engine.inputEvents.any { it is InputEvent.Key && it.keyCode == 66 })
            assertEquals(1, harness.engine.inputEvents.count { it is InputEvent.Key && it.keyCode == 65 && it.pressed })
            harness.vm.onSessionForeground()
            harness.settle(100)
            harness.vm.sendRemoteKeyDown(66).join()
            assertTrue(harness.engine.inputEvents.any { it is InputEvent.Key && it.keyCode == 66 && it.pressed })
        } finally {
            harness.close()
        }
    }

    @Test
    fun backgroundDefersTerminalEngineFeedbackUntilForeground() = runTest {
        val harness = newHarness(realTime = true)
        try {
            harness.vm.connect(vncHost, vncProfile)
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
            withContext(Dispatchers.Default) {
                withTimeout(5_000) { while (harness.engine.connectionEvents.subscriptionCount.value == 0) delay(10) }
            }
            harness.vm.onSessionBackground()
            harness.engine.connectionEvents.emit(ConnectionEvent.UnrecoverableError(RuntimeException("authentication denied")))
            harness.settle(100)
            assertEquals(ConnectionStatus.CONNECTED, harness.vm.container.stateFlow.value.connection.connectionStatus)
            assertEquals(0, harness.sideEffects().count { it is SessionSideEffect.ShowToast })
            harness.vm.onSessionForeground()
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.ERROR }
            harness.settle(2_500)
            assertEquals(1, harness.engine.connectCalls.get(), "A fatal engine error must not reuse an old network-retry reason")
            assertEquals(1, harness.sideEffects().count { it is SessionSideEffect.ShowToast })
        } finally {
            harness.close()
        }
    }

    @Test
    fun terminalFeedbackDuringHeldForegroundCleanupStillReachesUi() = runTest {
        val harness = newHarness(realTime = true)
        try {
            harness.vm.connect(vncHost, vncProfile)
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
            withContext(Dispatchers.Default) {
                withTimeout(5_000) { while (harness.engine.connectionEvents.subscriptionCount.value == 0) delay(10) }
            }
            harness.vm.sendRemoteKeyDown(65).join()
            harness.engine.keyReleaseGate = CompletableDeferred()
            harness.vm.onSessionBackground()
            withContext(Dispatchers.Default) {
                withTimeout(5_000) { harness.engine.keyReleaseEntered.await() }
            }
            harness.vm.onSessionForeground()
            harness.engine.connectionEvents.emit(ConnectionEvent.UnrecoverableError(RuntimeException("authentication denied")))
            harness.settle(100)
            harness.engine.keyReleaseGate!!.complete(Unit)
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.ERROR }
            assertEquals(1, harness.sideEffects().count { it is SessionSideEffect.ShowToast })
            assertEquals(1, harness.engine.connectCalls.get())
        } finally {
            harness.engine.keyReleaseGate?.complete(Unit)
            harness.close()
        }
    }

    // ── Scenario 2: transient failure retries through the backoff ──────────────

    @Test
    fun successfulEngineRecoveryRestoresConnectedStateAndLiteralInput() = runTest {
        val harness = newHarness(realTime = true)
        try {
            harness.vm.connect(vncHost, vncProfile)
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
            withContext(Dispatchers.Default) {
                withTimeout(5_000) { while (harness.engine.connectionEvents.subscriptionCount.value == 0) delay(10) }
            }
            harness.engine.connectionEvents.emit(ConnectionEvent.Reconnecting(1))
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.RECONNECTING }
            harness.vm.sendRemoteKeyDown(65).join()
            assertFalse(harness.engine.inputEvents.any { it is InputEvent.Key && it.keyCode == 65 })
            harness.engine.connectionEvents.emit(ConnectionEvent.Reconnected)
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED && it.connection.errorMessage == null }
            harness.vm.sendRemoteKeyDown(66).join()
            assertTrue(harness.engine.inputEvents.any { it is InputEvent.Key && it.keyCode == 66 && it.pressed })
            assertEquals(1, harness.engine.connectCalls.get(), "The recovering engine already opened its transport")
        } finally {
            harness.close()
        }
    }

    @Test
    fun unexpectedOwnedConnectionLossRecoversOnceAndRestoresInput() = runTest {
        val harness = newHarness(realTime = true)
        try {
            harness.vm.connect(vncHost, vncProfile)
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
            withContext(Dispatchers.Default) {
                withTimeout(5_000) { while (harness.engine.connectionEvents.subscriptionCount.value == 0) delay(10) }
            }
            harness.engine.connectionEvents.emit(ConnectionEvent.ConnectionLost)
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.RECONNECTING }
            harness.vm.onSessionBackground()
            harness.settle(2_500)
            assertEquals(1, harness.engine.connectCalls.get(), "Background time cannot consume another reconnect attempt")
            harness.vm.onSessionForeground()
            harness.vm.onSessionForeground()
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
            harness.vm.sendRemoteKeyDown(67).join()
            assertTrue(harness.engine.inputEvents.any { it is InputEvent.Key && it.keyCode == 67 && it.pressed })
            assertEquals(2, harness.engine.connectCalls.get())
        } finally {
            harness.close()
        }
    }

    @Test
    fun explicitExitRetiresDeferredOwnedLossBeforeForeground() = runTest {
        val harness = newHarness(realTime = true)
        try {
            harness.vm.connect(vncHost, vncProfile)
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
            withContext(Dispatchers.Default) {
                withTimeout(5_000) { while (harness.engine.connectionEvents.subscriptionCount.value == 0) delay(10) }
            }
            harness.vm.onSessionBackground()
            harness.engine.connectionEvents.emit(ConnectionEvent.ConnectionLost)
            harness.settle(100)
            harness.vm.disconnect().join()
            harness.vm.onSessionForeground()
            harness.settle(2_500)
            assertEquals(ConnectionStatus.DISCONNECTED, harness.vm.container.stateFlow.value.connection.connectionStatus)
            assertEquals(1, harness.engine.connectCalls.get())
            assertEquals(1, harness.sideEffects().count { it == SessionSideEffect.Disconnected })
        } finally {
            harness.close()
        }
    }

    @Test
    fun fileCancellationDoesNotBlockInputAndRetainsTruthfulTerminalResult() = runTest {
        val harness = newHarness(realTime = true)
        try {
            harness.vm.connect(vncHost, vncProfile)
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
            val uploading =
                FileTransferProgress(
                    "owned-file",
                    512,
                    512,
                    state = FileTransferState.WaitingForReceiver,
                    fileName = "notes.txt",
                    canCancel = true,
                )
            harness.engine.fileTransfers.value = listOf(uploading)
            harness.awaitFinalState { it.transfers.fileTransfers.singleOrNull() == uploading }
            assertText(Res.string.msg_finishing, formatFileTransferProgress(uploading), "notes.txt")
            harness.engine.cancelGate = CompletableDeferred()
            harness.vm.cancelFileTransfer(uploading.transferId).join()
            harness.awaitFinalState { it.transfers.fileTransfers.singleOrNull()?.state == FileTransferState.Cancelling }
            harness.vm.sendRemoteKeyDown(68).join()
            assertTrue(harness.engine.inputEvents.any { it is InputEvent.Key && it.keyCode == 68 && it.pressed })
            assertFalse(harness.engine.cancelGate!!.isCompleted, "Input must work while file cancellation is parked")
            harness.engine.cancelGate!!.complete(Unit)
            val cancelled = uploading.copy(state = FileTransferState.Cancelled)
            harness.engine.fileTransfers.value = listOf(cancelled)
            harness.awaitFinalState { it.transfers.fileTransfers.singleOrNull()?.state == FileTransferState.Cancelled }
            harness.vm.dismissFileTransfer(uploading.transferId).join()
            assertTrue(harness.vm.container.stateFlow.value.transfers.fileTransfers.isEmpty())
            // A later retained snapshot includes the dismissed terminal task.
            val next = uploading.copy(transferId = "next-file", state = FileTransferState.Pending)
            harness.engine.fileTransfers.value = listOf(cancelled, next)
            harness.awaitFinalState { it.transfers.fileTransfers == listOf(next) }
        } finally {
            harness.close()
        }
    }

    @Test
    fun newerCompletedTransfersKeepTheActiveTransferVisibleAndCancellable() = runTest {
        val harness = newHarness(realTime = true)
        try {
            harness.vm.connect(vncHost, vncProfile)
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
            val active = FileTransferProgress(
                "long-running-transfer",
                256,
                1_000_000,
                state = FileTransferState.Transferring,
                fileName = "large.zip",
                canCancel = true,
            )
            harness.engine.fileTransfers.value = listOf(active)
            harness.awaitFinalState { it.transfers.fileTransfers == listOf(active) }
            val completed = (1..16).map { index ->
                FileTransferProgress(
                    "tiny-$index",
                    1,
                    1,
                    state = FileTransferState.Completed,
                    fileName = "tiny-$index.txt",
                )
            }
            // Each retained snapshot is consumed by the actual observer and Orbit reducer.
            for (count in 1..16) {
                harness.engine.fileTransfers.value = listOf(active) + completed.take(count)
                harness.awaitFinalState { state ->
                    state.transfers.fileTransfers.any { it.transferId == "tiny-$count" }
                }
            }
            val retained = harness.vm.container.stateFlow.value.transfers.fileTransfers
            assertTrue(active in retained, "Completed history must not hide the still-active transfer or its Cancel action")
            assertEquals(16, retained.size)
            assertEquals((2..16).map { "tiny-$it" }, retained.filter { it.state.isTerminal }.map { it.transferId })
            harness.engine.cancelGate = CompletableDeferred()
            harness.vm.cancelFileTransfer(active.transferId).join()
            harness.awaitFinalState { state ->
                state.transfers.fileTransfers.any { it.transferId == active.transferId && it.state == FileTransferState.Cancelling }
            }
            withContext(Dispatchers.Default) {
                withTimeout(5_000) {
                    while (harness.engine.cancelledTransfers.isEmpty()) delay(10)
                }
            }
            assertEquals(listOf(active.transferId), harness.engine.cancelledTransfers.toList())
        } finally {
            harness.engine.cancelGate?.complete(Unit)
            harness.close()
        }
    }

    @Test
    fun retainedFileProgressKeepsOneUiIntentWhileOrbitDispatchIsBusy() = runTest {
        val harness = newHarness(realTime = true)
        val releaseDispatch = CountDownLatch(1)
        var heldIntent: Job? = null
        try {
            harness.vm.connect(vncHost, vncProfile)
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
            val delivered = Channel<List<FileTransferProgress>>(Channel.UNLIMITED)
            harness.engine.fileTransferDeliveries = delivered
            val progress = FileTransferProgress("busy-transfer", 0, 100, state = FileTransferState.Transferring)
            harness.engine.fileTransfers.value = listOf(progress)
            withContext(Dispatchers.Default) {
                withTimeout(5_000) { while (delivered.receive() != listOf(progress)) {} }
            }
            harness.awaitFinalState { it.transfers.fileTransfers == listOf(progress) }
            harness.vm.container.joinIntents()
            val dispatchEntered = CompletableDeferred<Unit>()
            heldIntent = harness.vm.intent {
                // Orbit launches intents Unconfined on its Default event loop. A synchronous,
                // bounded wait holds actual dispatch; a suspending wait would let it continue.
                dispatchEntered.complete(Unit)
                check(releaseDispatch.await(10, TimeUnit.SECONDS)) { "Test-held Orbit dispatch timed out" }
            }
            val completed = progress.copy(bytesTransferred = 100, state = FileTransferState.Completed)
            val next = FileTransferProgress("next-transfer", 77, 200, state = FileTransferState.Transferring)
            val queuedIntents: Int
            try {
                queuedIntents = withContext(Dispatchers.Default) {
                    withTimeout(5_000) {
                        dispatchEntered.await()
                        val parent = checkNotNull(harness.vm.container.scope.coroutineContext[Job])
                            .children.first { candidate -> candidate.children.any { it === heldIntent } }
                        // Acknowledge each actual observer callback returning, so a native-style
                        // retained StateFlow cannot silently skip the deliberately paced burst.
                        for (bytes in 1L..40L) {
                            val snapshot = listOf(progress.copy(bytesTransferred = bytes))
                            harness.engine.fileTransfers.value = snapshot
                            while (delivered.receive() != snapshot) {}
                        }
                        val finalSnapshot = listOf(completed, next)
                        harness.engine.fileTransfers.value = finalSnapshot
                        while (delivered.receive() != finalSnapshot) {}
                        check(!heldIntent.isCompleted) { "Actual Orbit dispatch was not held" }
                        parent.children.count()
                    }
                }
            } finally {
                // Release the real worker before all assertions and joins, including RED.
                releaseDispatch.countDown()
            }
            checkNotNull(heldIntent).join()
            harness.awaitFinalState { it.transfers.fileTransfers == listOf(completed, next) }
            harness.vm.sendRemoteKeyDown(68).join()
            assertTrue(harness.engine.inputEvents.any { it is InputEvent.Key && it.keyCode == 68 && it.pressed })
            assertTrue(queuedIntents <= 2, "Expected held probe plus at most one file UI intent; actual queued intents: $queuedIntents")
        } finally {
            releaseDispatch.countDown()
            heldIntent?.join()
            harness.close()
        }
    }

    @Test
    fun interruptionPreservesCompletedFilesAndRejectsStaleNonterminalProgress() = runTest {
        val harness = newHarness(realTime = true)
        try {
            harness.vm.connect(vncHost, vncProfile)
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
            val completed = FileTransferProgress("complete", 0, 0, state = FileTransferState.Completed)
            val active = FileTransferProgress("active", 20, 100, state = FileTransferState.Transferring)
            harness.engine.fileTransfers.value = listOf(completed, active)
            harness.awaitFinalState { it.transfers.fileTransfers.size == 2 }
            withContext(Dispatchers.Default) {
                withTimeout(5_000) { while (harness.engine.connectionEvents.subscriptionCount.value == 0) delay(10) }
            }
            harness.vm.onSessionBackground()
            harness.engine.connectionEvents.emit(ConnectionEvent.ConnectionLost)
            harness.settle(100)
            harness.vm.onSessionForeground()
            harness.awaitFinalState { it.transfers.fileTransfers.lastOrNull()?.state == FileTransferState.Interrupted }
            harness.engine.fileTransfers.value = listOf(completed, active.copy(bytesTransferred = 30))
            harness.settle(100)
            assertEquals(FileTransferState.Completed, harness.vm.container.stateFlow.value.transfers.fileTransfers.first().state)
            assertEquals(FileTransferState.Interrupted, harness.vm.container.stateFlow.value.transfers.fileTransfers.last().state)
        } finally {
            harness.close()
        }
    }

    // Use the real VM dispatcher and bounded native-connect gates: all five production
    // backoff slots are observed without a virtual clock racing Orbit's intent queue.
    @Test
    fun transientFailureArmsPolicyAndRetriesThroughBackoff() = runTest(timeout = 90.seconds) {
        val harness = newHarness(connectError = transientFailure, realTime = true)
        try {
            harness.armConnectGate()
            harness.vm.connect(vncHost, vncProfile)
            harness.releaseParkedConnect()

            val delays = listOf(2_000L, 4_000L, 8_000L, 16_000L, 30_000L)
            for (attempt in 0..4) {
                harness.awaitFinalState {
                    it.connection.connectionStatus == ConnectionStatus.RECONNECTING &&
                        it.connection.errorMessage.describe().startsWith("msg_reconnecting_try_of_in_s(${attempt + 1}, 5,")
                }
                // Wait for the actual backoff to admit native contact, then release that
                // one held connect. The next hop cannot run before its status is observed.
                harness.releaseParkedConnect(timeoutMs = delays[attempt] + 5_000)
            }

            // The budget is spent: ERROR with the exhausted copy and toast.
            val final =
                harness.awaitFinalState {
                    it.connection.connectionStatus == ConnectionStatus.ERROR &&
                        it.connection.errorMessage == uiText(Res.string.msg_couldn_t_reconnect_after_tries_tap_retry, 5) &&
                        harness.sideEffects().any { effect ->
                            effect is SessionSideEffect.ShowToast &&
                                effect.message == uiText(Res.string.msg_couldn_t_reconnect_after_tries, 5)
                        }
                }
            assertEquals(ConnectionStatus.ERROR, final.connection.connectionStatus)
            assertEquals(6, harness.engine.connectCalls.get(), "Initial connect + 5 policy attempts")
            assertEquals(
                1,
                harness.sideEffects().count {
                    it is SessionSideEffect.ShowToast &&
                        it.message == uiText(Res.string.msg_couldn_t_reconnect_after_tries, 5)
                },
                "The exhausted-budget toast is posted exactly once",
            )
        } finally {
            harness.close()
        }
    }

    // ── Scenario 3: recovery through the chain and via retryConnect ───────────

    @Test
    fun recoveryThroughBackoffAndRetryConnectFromDisconnected() = runTest {
        val harness = newHarness(connectError = transientFailure, realTime = true)
        try {
            val vm = harness.vm
            harness.armConnectGate()
            vm.connect(vncHost, vncProfile)
            harness.releaseParkedConnect()
            harness.awaitFinalState {
                it.connection.connectionStatus == ConnectionStatus.RECONNECTING &&
                    it.connection.errorMessage.describe().startsWith("msg_reconnecting_try_of_in_s(1, 5,")
            }

            // The host comes back mid-backoff: the pending attempt reconnects.
            harness.engine.connectError = null
            harness.releaseParkedConnect()
            val recovered = harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
            assertEquals(null, recovered.connection.errorMessage)
            assertEquals(2, harness.engine.connectCalls.get())

            // After an explicit exit, retryConnect resets the budget and
            // reconnects from DISCONNECTED.
            harness.vm.disconnect()
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.DISCONNECTED }
            harness.vm.retryConnect()
            harness.releaseParkedConnect()
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
        } finally {
            harness.close()
        }
    }
    // ── Scenario 4: exit emits Disconnected exactly once ───────────────────────

    @Test
    fun closedSessionLeavesNoJobAttachedToTheAppScope() = runTest {
        // Everything app-owned the fixture would otherwise put on the VM's parent.
        val appOwned = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val harness = newHarness(
            realTime = true,
            loggerScope = appOwned,
            receivedFilesHistory = createReceivedFilesHistory(appOwned),
        )
        try {
            val parent = checkNotNull(harness.vmScope.coroutineContext[Job])
            harness.vm.connect(vncHost, vncProfile)
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
            assertTrue(parent.children.any(), "A live session runs under the app scope")

            harness.vm.close()
            withContext(Dispatchers.Default) {
                withTimeout(10_000) { while (parent.children.any()) delay(20) }
            }
            assertTrue(harness.engine.disconnectCalls.get() >= 1, "Teardown still disposes the engine")
        } finally {
            harness.close()
            appOwned.cancel()
        }
    }

    @Test
    fun exitRequestedEmitsDisconnectedExactlyOnce() = runTest {
        val harness = newHarness()
        try {
            val vm = harness.vm
            harness.armConnectGate()
            vm.connect(vncHost, vncProfile)
            harness.releaseParkedConnect()
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
            assertTrue(harness.sideEffects().none { it == SessionSideEffect.Disconnected }, "A live session posts no exit effect")

            vm.disconnect()
            harness.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.DISCONNECTED }

            // A second back press (double disconnect) must be a no-op.
            withContext(Dispatchers.Default) { vm.disconnect().join() }
            testScheduler.runCurrent()
            harness.settle(400)

            val effects = harness.sideEffects()
            assertEquals(1, effects.count { it == SessionSideEffect.Disconnected }, "Exactly one Disconnected side effect")
            assertEquals(0, effects.count { it is SessionSideEffect.ShowToast }, "A clean exit posts no toast")
            assertTrue(harness.engine.disconnectCalls.get() >= 1, "The engine is torn down")
            assertEquals(ConnectionStatus.DISCONNECTED, vm.container.stateFlow.value.connection.connectionStatus)
        } finally {
            harness.close()
        }
    }

    @Test
    fun routeResolutionDiagnosisOutranksGenericConnectionCopy() {
        // A resolver that knows WHY (wrong tailnet) must not be flattened into
        // "Network timeout" or "Couldn't connect" by the kind classifier.
        val diagnosis =
            "This computer isn’t in the Tailscale network this device is connected to — switch to the right tailnet and try again."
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

    @Test
    fun ownerCompletionHistorySurvivesViewModelClosureAndNewHostWithoutReusingWireIds() = runTest {
        // This is an injected receipt-authority seam, not native FD/physical Save acceptance.
        val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val valid = java.util.concurrent.ConcurrentHashMap.newKeySet<String>().apply {
            addAll((0..19).map { "receipt-$it" })
            add("other-host-receipt")
        }
        val opens = ConcurrentLinkedQueue<String>()
        val forgotten = ConcurrentLinkedQueue<String>()
        val saved = ConcurrentLinkedQueue<UiText>()
        val saveEntered = CompletableDeferred<Job>()
        val finishSave = CompletableDeferred<Unit>()
        val history = ReceivedFilesHistory(
            parentScope = appScope,
            open = { token ->
                opens.add(token)
                if (token !in valid) {
                    Result.failure(IllegalStateException("Unknown receipt"))
                } else {
                    Result.success(object : ReceivedFileSource {
                        override val name = "$token.txt"
                        override val size = 4L
                        private var active = true
                        private var offset = 0
                        override fun validate() {
                            check(active && token in valid)
                        }
                        override fun readChunk(maxBytes: Int): ByteArray {
                            validate()
                            val end = (offset + maxBytes).coerceAtMost(4)
                            return byteArrayOf(1, 2, 3, 4).copyOfRange(offset, end).also { offset = end }
                        }
                        override fun close() {
                            active = false
                        }
                    })
                }
            },
            forget = { token ->
                valid.remove(token)
                forgotten.add(token)
                Result.success(Unit)
            },
            export = { source, available ->
                try {
                    source.validate()
                    assertTrue(available())
                    saveEntered.complete(currentCoroutineContext()[Job]!!)
                    finishSave.await()
                    assertTrue(available(), "Session exit must not revoke an app-owned receipt")
                    Result.success(ReceivedFileExportOutcome.Saved)
                } finally {
                    source.close()
                }
            },
        )
        val listener = appScope.launch(start = CoroutineStart.UNDISPATCHED) { history.messages.collect(saved::add) }
        val first = newHarness(realTime = true, receivedFilesHistory = history)
        var second: Harness? = null
        try {
            first.vm.connect(vncHost, vncProfile)
            first.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
            val deliveries = Channel<List<FileTransferProgress>>(Channel.UNLIMITED)
            first.engine.fileTransferDeliveries = deliveries
            val completed = (0..19).map { index ->
                FileTransferProgress(
                    transferId = "wire-$index",
                    bytesTransferred = 4,
                    totalBytes = 4,
                    state = FileTransferState.Completed,
                    direction = com.lumina.engine.protocol.TransferDirection.DOWNLOAD,
                    fileName = "wire-name",
                    receivedFileToken = "receipt-$index",
                )
            }
            first.engine.fileTransfers.value = completed
            withContext(Dispatchers.Default) {
                withTimeout(15_000) {
                    while (deliveries.receive() !=
                        completed
                    ) { /* Await the actual observer completion. */ }
                }
            }
            first.awaitFinalState { it.transfers.fileTransfers.size == 16 }
            assertEquals(20, history.entries.value.size, "Capture occurs before terminal UI coalescing drops older rows")
            assertEquals((0..19).map { "receipt-$it" }, history.entries.value.map { it.token })
            assertTrue(history.entries.value.all { it.hostId == vncHost })
            assertTrue(history.entries.value.all { it.fileName == "${it.token}.txt" && it.size == 4L })
            val repeated = completed.map { it.copy(fileName = "new-wire-name") }
            first.engine.fileTransfers.value = repeated
            withContext(Dispatchers.Default) {
                withTimeout(15_000) {
                    while (deliveries.receive() !=
                        repeated
                    ) { /* Await the actual repeated observer snapshot. */ }
                }
            }
            assertEquals(20, opens.size, "Repeated snapshots do not reopen or reorder retained receipts")

            first.vm.exportReceivedFile("receipt-19").join()
            val saveOwner = withContext(Dispatchers.Default) { withTimeout(15_000) { saveEntered.await() } }
            first.awaitFinalState { "receipt-19" in it.transfers.exportingReceivedFileTokens }
            first.vm.close()
            first.close()
            assertTrue(saveOwner.isActive, "Save belongs to the app scope rather than the closed session factory")
            assertEquals(setOf("receipt-19"), history.exportingTokens.value)
            finishSave.complete(Unit)
            withContext(Dispatchers.Default) { withTimeout(15_000) { saveOwner.join() } }
            assertTrue(history.exportingTokens.value.isEmpty())
            withContext(Dispatchers.Default) { withTimeout(5_000) { while (saved.isEmpty()) delay(10) } }
            assertEquals(listOf(uiText(Res.string.pio_file_saved)), saved.toList())

            val replacement = newHarness(realTime = true, receivedFilesHistory = history)
            second = replacement
            val otherHost = "vnc://other.local:5900"
            replacement.vm.connect(otherHost, vncProfile.copy(hostId = otherHost, name = "Other"))
            replacement.awaitFinalState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
            assertTrue(
                replacement.vm.container.stateFlow.value.transfers.fileTransfers.isEmpty(),
                "Fresh session rows are not borrowed from previous owners",
            )
            replacement.engine.fileTransfers.value = listOf(completed.last().copy(receivedFileToken = "other-host-receipt"))
            replacement.awaitFinalState { it.transfers.fileTransfers.singleOrNull()?.receivedFileToken == "other-host-receipt" }
            assertEquals(21, history.entries.value.size)
            assertEquals(otherHost, history.entries.value.last().hostId, "Same wire ID does not merge independent host receipts")
            history.dismiss("receipt-19").join()
            assertEquals(listOf("receipt-19"), forgotten.toList())
            assertTrue(history.entries.value.any { it.token == "other-host-receipt" })
            assertTrue("other-host-receipt" in valid)
        } finally {
            first.close()
            second?.close()
            finishSave.complete(Unit)
            history.close().join()
            listener.cancel()
            appScope.cancel()
        }
    }

    // ── Stand-ins ─────────────────────────────────────

    /** Scripted engine: connect() succeeds or fails per [connectError]; every flow is cold-empty. */
    private class ScriptedProtocolEngine(override val transport: TransportType = TransportType.VNC) : ProtocolEngine {
        val displays = MutableStateFlow<List<RemoteDisplay>>(emptyList())
        override fun observeDisplays(): Flow<List<RemoteDisplay>> = displays
        override suspend fun selectDisplay(index: Int) = Result.success(Unit)
        override val scrollDirectionHandledByHost: Boolean get() = transport == TransportType.QUIC

        @Volatile var reversed = false
        override suspend fun setReverseScroll(enabled: Boolean): Result<Unit> {
            reversed = enabled
            return Result.success(Unit)
        }
        override var cursorPresentation = com.lumina.engine.protocol.CursorPresentation.Unspecified
        override var sessionGeneration = 0L
        val connectCalls = AtomicInteger()
        val disconnectCalls = AtomicInteger()

        @Volatile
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

        @Volatile
        private var connected = false
        override val isConnected: Boolean get() = connected
        var actualEndpoint: String? = null
        override val connectedEndpoint: String? get() = actualEndpoint.takeIf { connected }

        override suspend fun connect(session: NegotiatedSession): Result<Unit> {
            val gate = connectGate
            if (gate != null) {
                parked.incrementAndGet()
                try {
                    gate.await()
                } finally {
                    parked.decrementAndGet()
                }
            }
            // Count only connects that actually ran: a parked-then-cancelled
            // attempt must not register as a reconnect.
            connectCalls.incrementAndGet()
            val error = connectError
            return if (error != null) {
                Result.failure(error)
            } else {
                connected = true
                sessionGeneration++
                reversed = false
                Result.success(Unit)
            }
        }

        val disconnectEntered = CompletableDeferred<Unit>()

        @Volatile
        var disconnectGate: CompletableDeferred<Unit>? = null
        override suspend fun disconnect(): Result<Unit> {
            disconnectCalls.incrementAndGet()
            disconnectEntered.complete(Unit)
            disconnectGate?.await()
            connected = false
            return Result.success(Unit)
        }

        val mediaChanges = ConcurrentLinkedQueue<Boolean>()
        val mediaEntered = CompletableDeferred<Unit>()
        val mediaReturned = CompletableDeferred<Unit>()

        @Volatile
        var mediaReply: CompletableDeferred<Result<Unit>>? = null
        override suspend fun setDesktopVideoEnabled(enabled: Boolean): Result<Unit> {
            mediaChanges.add(enabled)
            mediaEntered.complete(Unit)
            try {
                return mediaReply?.await() ?: Result.success(Unit)
            } finally {
                mediaReturned.complete(Unit)
            }
        }

        @Volatile var companionSnapshot = DesktopCompanionSnapshot(schema = 1, supported = true, videoEnabled = true)
        val desktopActions = ConcurrentLinkedQueue<DesktopCompanionAction>()
        override suspend fun invokeDesktopAction(action: DesktopCompanionAction): Result<DesktopCompanionSnapshot> {
            desktopActions.add(action)
            companionSnapshot = companionSnapshot.copy(
                operation = DesktopCompanionOperation(
                    if (action.type ==
                        "menu_action"
                    ) {
                        "Launch app"
                    } else {
                        "Theme"
                    },
                    "running",
                    actionId = action.actionId,
                ),
            )
            return Result.success(companionSnapshot)
        }
        override suspend fun fetchDesktopCompanion(): Result<DesktopCompanionSnapshot> = if (transport == TransportType.QUIC) {
            Result.success(companionSnapshot)
        } else {
            super<ProtocolEngine>.fetchDesktopCompanion()
        }

        val connectionEvents = MutableSharedFlow<ConnectionEvent>(extraBufferCapacity = 16)
        override fun observeConnectionEvents(): Flow<ConnectionEvent> = connectionEvents
        val fileTransfers = MutableStateFlow<List<FileTransferProgress>>(emptyList())

        @Volatile
        var fileTransferDeliveries: Channel<List<FileTransferProgress>>? = null
        override fun observeFileTransfers(): Flow<List<FileTransferProgress>> = flow {
            fileTransfers.collect { snapshot ->
                emit(snapshot)
                fileTransferDeliveries?.send(snapshot)
            }
        }

        @Volatile
        var cancelGate: CompletableDeferred<Unit>? = null
        val cancelledTransfers = ConcurrentLinkedQueue<String>()
        override suspend fun cancelFileTransfer(transferId: String): Result<Unit> {
            cancelledTransfers.add(transferId)
            cancelGate?.await()
            return Result.success(Unit)
        }

        val directoryCalls = ConcurrentLinkedQueue<String>()

        @Volatile
        var directoryReply: CompletableDeferred<Result<RemoteDirectoryListing>>? = null
        override suspend fun listRemoteDirectory(path: String): Result<RemoteDirectoryListing> {
            directoryCalls.add(path)
            return directoryReply?.await() ?: Result.success(RemoteDirectoryListing(currentPath = path.ifBlank { "/current" }))
        }

        val frames = MutableStateFlow<VideoFrame?>(null)
        override fun observeVideoFrames(): Flow<VideoFrame> = frames.filterNotNull()
        override fun observeMetrics(): Flow<StreamMetrics> = emptyFlow()
        val inputEvents = ConcurrentLinkedQueue<InputEvent>()

        @Volatile
        var keyReleaseGate: CompletableDeferred<Unit>? = null
        val keyReleaseEntered = CompletableDeferred<Unit>()

        override suspend fun sendInputEvent(event: InputEvent): Result<Unit> {
            inputEvents.add(event)
            if (event is InputEvent.Key && !event.pressed && keyReleaseGate != null) {
                keyReleaseEntered.complete(Unit)
                keyReleaseGate?.await()
            }
            return Result.success(Unit)
        }
        override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> = Result.success(Unit)
        override suspend fun requestFileTransfer(request: FileTransferRequest): Result<FileTransferHandle> =
            Result.success(FileTransferHandle(id = "test", totalBytes = 0))
        override suspend fun startAudio(): Result<Unit> = Result.success(Unit)
        override suspend fun stopAudio(): Result<Unit> = Result.success(Unit)
        override suspend fun sendAudioFrame(frame: AudioFrame): Result<Unit> = Result.success(Unit)
    }

    private class ScriptedEngineFactory(
        private val engine: ProtocolEngine,
        private val replacement: ProtocolEngine? = null,
        private val secondReplacement: ProtocolEngine? = null,
    ) : ProtocolEngineFactory {
        private val creates = AtomicInteger()
        override fun create(transport: TransportType, capabilities: Capability): ProtocolEngine = when (creates.getAndIncrement()) {
            0 -> engine
            1 -> replacement ?: engine
            else -> secondReplacement ?: replacement ?: engine
        }
        override fun supportedTransports(): List<TransportType> = listOf(engine.transport)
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
        override suspend fun saveMachineAtomic(
            profile: ConnectionProfile,
            host: RemoteHost?,
            vncPassword: String?,
            sshPassword: String?,
            rdpPassword: String?,
        ) {
            saveProfile(profile)
        }

        override suspend fun deleteMachineCascade(hostId: String) {
            profiles.clear()
        }

        override suspend fun profileForHostId(hostId: String): ConnectionProfile? =
            profiles.firstOrNull { it.hostId == hostId || it.id == hostId }
    }
}
