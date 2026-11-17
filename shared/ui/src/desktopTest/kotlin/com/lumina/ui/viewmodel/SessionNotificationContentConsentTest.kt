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
import com.lumina.engine.protocol.DesktopCompanionNotification
import com.lumina.engine.protocol.DesktopCompanionSnapshot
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * N06 consent at the real state boundary: the VM's snapshot reducers strip
 * notification bodies unless the connected computer was opted in, and turning
 * consent off clears bodies already sitting in state. Everything is the
 * production [SessionViewModel] over in-memory fakes (same pattern as
 * [SessionViewModelCharacterizationTest]); the engine's companion fetch is
 * scripted per test.
 */
class SessionNotificationContentConsentTest {
    private val vncHost = "vnc://box.local:5900"
    private val vncProfile = ConnectionProfile(
        id = "vnc_box",
        name = "Box",
        hostId = "vnc://box.local:5900",
        vncAuthMode = VncAuthMode.NONE,
    )

    private fun hostSnapshot() = DesktopCompanionSnapshot(
        schema = 1,
        supported = true,
        videoEnabled = false,
        notifications = listOf(
            DesktopCompanionNotification(1, "Ghostty", "Build finished", "Tests passed in 4s"),
            DesktopCompanionNotification(2, "Signal", "Ada", "Are you joining the call?"),
        ),
    )

    private class Harness(
        val vm: SessionViewModel,
        val engine: ScriptedCompanionEngine,
        val configRepository: FakeConfigRepository,
        private val scheduler: TestCoroutineScheduler,
        private val vmScope: CoroutineScope,
    ) {
        suspend fun awaitState(timeoutMs: Long = 30_000, predicate: (SessionUiState) -> Boolean): SessionUiState =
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
        }
    }

    private fun TestScope.newHarness(): Harness {
        val vmScope = CoroutineScope(coroutineContext.minusKey(Job) + SupervisorJob())
        val engine = ScriptedCompanionEngine()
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
        val logDir = Files.createTempDirectory("lumina-consent-test")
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
                receivedFilesHistory = com.lumina.ui.platform.createReceivedFilesHistory(vmScope),
            )
        return Harness(vm, engine, configRepository, testScheduler, vmScope)
    }

    @Test fun consentOffStripsBodiesBeforeTheyReachState() = runTest {
        val harness = newHarness()
        try {
            harness.engine.companionSnapshot = hostSnapshot()
            harness.vm.connect(vncHost, vncProfile)
            val state = harness.awaitState {
                it.connection.connectionStatus == ConnectionStatus.CONNECTED &&
                    it.companion.companionSnapshot != null
            }

            val notifications = state.companion.companionSnapshot!!.notifications
            assertEquals(2, notifications.size, "The count the indicator shows must survive")
            assertEquals(listOf("Ghostty", "Signal"), notifications.map { it.app })
            assertTrue(notifications.all { it.summary.isBlank() && it.body.isBlank() }, "Bodies never enter UI state without consent")
            assertEquals(false, state.companion.notificationContentEnabled)
        } finally {
            harness.close()
        }
    }

    @Test fun consentOnLetsBodiesPassAndTogglingOffClearsReceivedOnes() = runTest {
        val harness = newHarness()
        try {
            harness.engine.companionSnapshot = hostSnapshot()
            harness.vm.connect(vncHost, vncProfile)
            harness.awaitState { it.connection.connectionStatus == ConnectionStatus.CONNECTED && it.companion.companionSnapshot != null }

            harness.vm.setNotificationContent(true)
            harness.vm.refreshDesktopCompanion()
            val withConsent =
                harness.awaitState {
                    it.companion.notificationContentEnabled &&
                        it.companion.companionSnapshot?.notifications?.any { n -> n.body.isNotBlank() } == true
                }
            assertEquals("Tests passed in 4s", withConsent.companion.companionSnapshot!!.notifications.first { it.id == 1L }.body)

            // Toggle off: bodies already in state leave immediately, without a refresh.
            harness.vm.setNotificationContent(false)
            val cleared =
                harness.awaitState {
                    !it.companion.notificationContentEnabled &&
                        it.companion.companionSnapshot?.notifications?.all { n -> n.body.isBlank() && n.summary.isBlank() } == true
                }
            assertEquals(2, cleared.companion.companionSnapshot!!.notifications.size, "The count survives the clear")
        } finally {
            harness.close()
        }
    }

    private class ScriptedCompanionEngine : ProtocolEngine {
        var companionSnapshot: DesktopCompanionSnapshot? = null

        override val transport: TransportType = TransportType.VNC
        override val isConnected: Boolean get() = true

        override suspend fun connect(session: NegotiatedSession): Result<Unit> = Result.success(Unit)
        override suspend fun disconnect(): Result<Unit> = Result.success(Unit)
        override fun observeVideoFrames(): Flow<VideoFrame> = emptyFlow()
        override fun observeMetrics(): Flow<StreamMetrics> = emptyFlow()
        override suspend fun sendInputEvent(event: InputEvent): Result<Unit> = Result.success(Unit)
        override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> = Result.success(Unit)
        override suspend fun requestFileTransfer(request: FileTransferRequest): Result<FileTransferHandle> =
            Result.success(FileTransferHandle(id = "test", totalBytes = 0))
        override suspend fun startAudio(): Result<Unit> = Result.success(Unit)
        override suspend fun stopAudio(): Result<Unit> = Result.success(Unit)
        override suspend fun sendAudioFrame(frame: AudioFrame): Result<Unit> = Result.success(Unit)
        override suspend fun fetchDesktopCompanion(): Result<DesktopCompanionSnapshot> = companionSnapshot?.let { Result.success(it) }
            ?: Result.failure(IllegalStateException("no scripted snapshot"))
    }

    private class ScriptedEngineFactory(private val engine: ProtocolEngine) : ProtocolEngineFactory {
        override fun create(transport: TransportType, capabilities: Capability): ProtocolEngine = engine
        override fun supportedTransports(): List<TransportType> = listOf(TransportType.VNC)
    }

    private class RecordingConnectivityManager : ConnectivityManager {
        override fun observeConnectionState(): Flow<ConnectionState> = MutableStateFlow(ConnectionState())
        override suspend fun discoverHosts(forceLocalDiscovery: Boolean, localOnly: Boolean): List<com.lumina.domain.model.RemoteHost> =
            emptyList()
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
        override fun observeActiveSession(): Flow<NegotiatedSession?> = MutableStateFlow(null)
        override fun observeMetrics(): Flow<StreamMetrics> = MutableStateFlow(StreamMetrics())
        override suspend fun getProfiles(): List<ConnectionProfile> = emptyList()
        override suspend fun saveProfile(profile: ConnectionProfile) = Unit
        override suspend fun deleteProfile(id: String) = Unit
        override suspend fun saveMachineAtomic(
            profile: ConnectionProfile,
            host: com.lumina.domain.model.RemoteHost?,
            vncPassword: String?,
            sshPassword: String?,
        rdpPassword: String?,
        ) = Unit
        override suspend fun deleteMachineCascade(hostId: String) = Unit
        override suspend fun profileForHostId(hostId: String): ConnectionProfile? = null
    }

    /** Dynamic (non-builtin) plugin loads never happen in these scenarios. */
    private object UnusedPluginLoader : PluginLoader {
        override suspend fun load(metadata: PluginMetadata, bytes: ByteArray): LuminaPlugin =
            throw IllegalStateException("Dynamic plugin loading is not part of these scenarios")
        override suspend fun unload(pluginId: String) = Unit
        override fun loadedPlugins(): List<PluginMetadata> = emptyList()
    }
}
