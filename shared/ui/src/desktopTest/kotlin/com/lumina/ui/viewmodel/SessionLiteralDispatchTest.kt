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
import com.lumina.engine.protocol.ClipboardPayload
import com.lumina.engine.protocol.FileTransferHandle
import com.lumina.engine.protocol.FileTransferRequest
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.ProtocolEngineFactory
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
import com.lumina.ui.viewmodel.session.NoOpHostRepository
import com.lumina.ui.viewmodel.session.SessionConnectCoordinator
import com.lumina.ui.viewmodel.session.SessionInputActions
import com.lumina.ui.viewmodel.session.SessionMediaServices
import com.lumina.ui.viewmodel.session.SessionRemoteIo
import com.lumina.ui.viewmodel.session.SessionTextDeliveryState
import com.lumina.ui.viewmodel.session.SessionTextRoute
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

    /** Engine stand-in that records wire input; [inputError] fails every send. */
    private class RecordingInputEngine : ProtocolEngine {
        val sent = mutableListOf<InputEvent>()
        var inputError: Throwable? = null

        override val transport: TransportType = TransportType.VNC
        override val isConnected: Boolean = true

        override suspend fun connect(session: NegotiatedSession): Result<Unit> = Result.success(Unit)
        override suspend fun disconnect(): Result<Unit> = Result.success(Unit)
        override fun observeVideoFrames(): Flow<VideoFrame> = emptyFlow()
        override fun observeMetrics(): Flow<StreamMetrics> = emptyFlow()

        override suspend fun sendInputEvent(event: InputEvent): Result<Unit> {
            inputError?.let { return Result.failure(it) }
            sent += event
            return Result.success(Unit)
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

    @Test fun deliveredLiteralInputArrivesMappedThroughTheSessionReferenceFrame() = runTest {
        val harness = newHarness()
        try {
            harness.connectAndAwait()

            harness.vm.sendLiteralInput(
                listOf(SunshineInputEvent.MoveAbsolute(0.5f, 0.5f), SunshineInputEvent.Button(0, true)),
            )

            harness.awaitFinalState { _ -> harness.engine.sent.isNotEmpty() }
            // No displays are known on this fixture, so the documented fallback
            // frame (1920×1080) places the center touch at (960, 540).
            assertEquals(
                listOf(InputEvent.MouseMove(960, 540), InputEvent.MouseButton(0, true)),
                harness.engine.sent,
            )
            assertTrue(harness.sideEffects().none { it is SessionSideEffect.ShowToast }, "A delivered batch posts no toast")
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
