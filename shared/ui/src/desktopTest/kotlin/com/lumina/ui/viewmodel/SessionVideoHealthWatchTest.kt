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
import com.lumina.ui.viewmodel.session.VIDEO_HEALTH_WATCH_TICK_MS
import com.lumina.ui.viewmodel.session.VIDEO_PRESENTATION_THRESHOLD_MS
import com.lumina.ui.viewmodel.session.VIDEO_STARTING_GRACE_MS
import com.lumina.ui.viewmodel.session.VideoHealth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * VM-level virtual-time tests for the live video-health side-channel,
 * mirroring the [SessionViewModelCharacterizationTest] stand-in pattern
 * (real Orbit container, in-memory collaborators, scripted engine) with one
 * addition: the engine's frame/metrics flows are hot and emittable, and the
 * watcher's clock is driven by the test, so every threshold is exercised on
 * virtual time.
 *
 * Contract under test:
 *  - connected + frames → Live;
 *  - connected + a fresh host idle-healthy statement, no frames →
 *    IdleButHealthy (static desktop is NOT an alarm);
 *  - connected + live metrics but no frames and no idle statement past the
 *    threshold → Interrupted (metrics must never rescue the picture);
 *  - connected + nothing at all past the Starting grace → Interrupted;
 *  - a disconnect is NOT an interruption (honest disconnect states own that);
 *  - a new frame recovers an interruption.
 */
class SessionVideoHealthWatchTest {
    private val vncHost = "vnc://box.local:5900"
    private val vncProfile = ConnectionProfile(
        id = "vnc_box",
        name = "Box",
        hostId = "vnc://box.local:5900",
        vncAuthMode = VncAuthMode.NONE,
    )

    private class Harness(
        val vm: SessionViewModel,
        val engine: EmittableProtocolEngine,
        val scheduler: TestCoroutineScheduler,
        val clock: AtomicLong,
        private val vmScope: CoroutineScope,
    ) {
        /** Drives the fake clock and the watcher tick together, then lets the Default-thread observer drain. */
        suspend fun tick(ms: Long = VIDEO_HEALTH_WATCH_TICK_MS) {
            clock.addAndGet(ms)
            scheduler.advanceTimeBy(ms)
            scheduler.runCurrent()
            withContext(Dispatchers.Default) { delay(50) }
        }

        suspend fun awaitState(
            timeoutMs: Long = 15_000,
            predicate: (com.lumina.ui.viewmodel.SessionUiState) -> Boolean,
        ): com.lumina.ui.viewmodel.SessionUiState = withContext(Dispatchers.Default) {
            withTimeout(timeoutMs) {
                var last = vm.container.stateFlow.value
                while (!predicate(last)) {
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
        // Same detachment as the characterization harness: the VM's long-lived
        // collectors (watcher included) share the test scheduler's virtual
        // clock without being waited on by runTest.
        val vmScope = CoroutineScope(coroutineContext.minusKey(Job) + SupervisorJob())
        val engine = EmittableProtocolEngine()
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        LuminaDatabase.Schema.create(driver)
        val vault = CredentialVault(LuminaDatabase(driver))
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
        val logDir = Files.createTempDirectory("lumina-stall-vm-test")
        val clock = AtomicLong(1_000_000)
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
                // e2ee=false VNC fixture: the bridge is never invoked.
                rustBridge = RustEngineBridge(),
                credentialVault = vault,
                parentScope = vmScope,
            )
        vm.videoStallNowMs = { clock.get() }
        return Harness(vm, engine, testScheduler, clock, vmScope)
    }

    private suspend fun Harness.connectAndArm() {
        vm.connect(vncHost, vncProfile)
        awaitState { it.connectionStatus == ConnectionStatus.CONNECTED }
        // CONNECTED is reduced just before the engine observer attaches; let
        // the Default-thread collectors come up before driving the clock.
        withContext(Dispatchers.Default) { delay(250) }
    }

    @Test
    fun connectedStreamWithoutSignalsIsStartingWithinGraceThenInterrupted() = runTest {
        val harness = newHarness()
        try {
            harness.connectAndArm()
            assertEquals(VideoHealth.Starting, harness.vm.videoHealth.value)
            // One tick per watch cadence up to the grace boundary (15s,
            // matching the Sunshine watchdog budget): still Starting…
            repeat((VIDEO_STARTING_GRACE_MS / VIDEO_HEALTH_WATCH_TICK_MS).toInt()) { harness.tick() }
            assertEquals(VideoHealth.Starting, harness.vm.videoHealth.value, "Within the grace the path is Starting")
            // …two more silent ticks cross the 15s grace (14s + 4s).
            harness.tick()
            harness.tick()
            assertEquals(
                VideoHealth.Interrupted,
                harness.vm.videoHealth.value,
                "No frame and no idle statement past the grace is an interruption",
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun framesKeepAConnectedStreamLive() = runTest {
        val harness = newHarness()
        try {
            harness.connectAndArm()
            var timestampUs = 0L
            // Frame every 2s for 20s — well past one presentation threshold.
            repeat(10) {
                harness.engine.emitFrame(timestampUs)
                timestampUs += 1_000_000
                withContext(Dispatchers.Default) { delay(50) }
                harness.tick()
                assertEquals(VideoHealth.Live, harness.vm.videoHealth.value, "A stream that keeps presenting frames stays Live")
            }
        } finally {
            harness.close()
        }
    }

    @Test
    fun metricsAloneNeverRescueAFrozenPicture() = runTest {
        val harness = newHarness()
        try {
            harness.connectAndArm()
            // Prime the path with one frame, then the picture freezes while
            // generic metrics keep ticking — the reviewer's failing case.
            harness.engine.emitFrame(0)
            withContext(Dispatchers.Default) { delay(50) }
            harness.tick()
            assertEquals(VideoHealth.Live, harness.vm.videoHealth.value)
            var latency = 1.0
            repeat((VIDEO_PRESENTATION_THRESHOLD_MS / VIDEO_HEALTH_WATCH_TICK_MS).toInt() + 1) {
                harness.engine.emitMetrics(latency)
                latency += 1.0
                withContext(Dispatchers.Default) { delay(50) }
                harness.tick()
            }
            assertEquals(
                VideoHealth.Interrupted,
                harness.vm.videoHealth.value,
                "Live metrics must never prove a frozen picture healthy",
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun idleHealthyStatementsKeepAFramelessStreamIdleButHealthy() = runTest {
        val harness = newHarness()
        try {
            harness.connectAndArm()
            // Static desktop: no frame EVER arrives, but the host keeps
            // sending its explicit idle-healthy production statement.
            repeat(10) {
                harness.engine.emitIdleHealthy()
                withContext(Dispatchers.Default) { delay(50) }
                harness.tick()
                assertEquals(
                    VideoHealth.IdleButHealthy,
                    harness.vm.videoHealth.value,
                    "A host-reported unchanged desktop is idle, not interrupted",
                )
            }
        } finally {
            harness.close()
        }
    }

    @Test
    fun idleHealthyGoingQuietDegradesToInterrupted() = runTest {
        val harness = newHarness()
        try {
            harness.connectAndArm()
            harness.engine.emitIdleHealthy()
            withContext(Dispatchers.Default) { delay(50) }
            harness.tick()
            assertEquals(VideoHealth.IdleButHealthy, harness.vm.videoHealth.value)
            // The host stops relaying (worker died or encodes elsewhere):
            // past the idle freshness the path must not stay idle forever.
            repeat(6) { harness.tick() }
            assertEquals(
                VideoHealth.Interrupted,
                harness.vm.videoHealth.value,
                "A stale idle statement must degrade to Interrupted",
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun disconnectIsNotAnInterruptionAndClearsOne() = runTest {
        val harness = newHarness()
        try {
            harness.connectAndArm()
            repeat((VIDEO_STARTING_GRACE_MS / VIDEO_HEALTH_WATCH_TICK_MS).toInt() + 1) { harness.tick() }
            assertEquals(
                VideoHealth.Interrupted,
                harness.vm.videoHealth.value,
                "Precondition: silent stream past the grace was interrupted",
            )

            harness.vm.disconnect()
            harness.awaitState { it.connectionStatus == ConnectionStatus.DISCONNECTED }
            harness.tick()

            assertEquals(
                VideoHealth.Unavailable,
                harness.vm.videoHealth.value,
                "A disconnect already has honest states; the health channel must not outlive the session",
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun aNewFrameRecoversAnInterruption() = runTest {
        val harness = newHarness()
        try {
            harness.connectAndArm()
            repeat((VIDEO_STARTING_GRACE_MS / VIDEO_HEALTH_WATCH_TICK_MS).toInt() + 1) { harness.tick() }
            assertEquals(
                VideoHealth.Interrupted,
                harness.vm.videoHealth.value,
                "Precondition: silent stream past the grace was interrupted",
            )

            harness.engine.emitFrame(0)
            withContext(Dispatchers.Default) { delay(100) }
            harness.tick()

            assertEquals(VideoHealth.Live, harness.vm.videoHealth.value, "Frames resumed: the interruption must clear to Live")
        } finally {
            harness.close()
        }
    }

    // ── Stand-ins ─────────────────────────────────────

    /** Scripted engine with hot frame/metrics flows the test can emit into. */
    private class EmittableProtocolEngine : ProtocolEngine {
        private val frames = MutableStateFlow<VideoFrame?>(null)
        private val metrics = MutableStateFlow(StreamMetrics())
        private var connected = false

        override val transport: TransportType = TransportType.VNC
        override val isConnected: Boolean get() = connected

        fun emitFrame(timestampUs: Long) {
            frames.value = VideoFrame(width = 4, height = 4, timestampUs = timestampUs, data = ByteArray(4 * 4 * 4), stride = 16)
        }

        fun emitMetrics(latencyMs: Double) {
            metrics.value = StreamMetrics(latencyMs = latencyMs)
        }

        private var idleRelayCount = 0L

        fun emitIdleHealthy() {
            // Distinct payloads on purpose: the StateFlow dedups equal values,
            // while the real host relays a fresh statement every 2 s.
            idleRelayCount += 1
            metrics.value = StreamMetrics(desktopIdleHealthy = true, latencyMs = idleRelayCount.toDouble())
        }

        override suspend fun connect(session: NegotiatedSession): Result<Unit> {
            connected = true
            return Result.success(Unit)
        }

        override suspend fun disconnect(): Result<Unit> {
            connected = false
            return Result.success(Unit)
        }

        override fun observeVideoFrames(): Flow<VideoFrame> = frames.filterNotNull()
        override fun observeMetrics(): Flow<StreamMetrics> = metrics
        override suspend fun sendInputEvent(event: InputEvent): Result<Unit> = Result.success(Unit)
        override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> = Result.success(Unit)
        override suspend fun requestFileTransfer(request: FileTransferRequest): Result<FileTransferHandle> =
            Result.success(FileTransferHandle(id = "test", totalBytes = 0))
        override suspend fun startAudio(): Result<Unit> = Result.success(Unit)
        override suspend fun stopAudio(): Result<Unit> = Result.success(Unit)
        override suspend fun sendAudioFrame(frame: AudioFrame): Result<Unit> = Result.success(Unit)
    }

    private class StaticEngineFactory(private val engine: ProtocolEngine) : ProtocolEngineFactory {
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
