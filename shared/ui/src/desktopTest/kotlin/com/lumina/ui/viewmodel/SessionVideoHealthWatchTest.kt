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
import com.lumina.domain.model.ColorSpace
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.ConnectivityPath
import com.lumina.domain.model.FrameRateCap
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.RemoteHost
import com.lumina.domain.model.RemotePointerMode
import com.lumina.domain.model.Resolution
import com.lumina.domain.model.ResolutionCap
import com.lumina.domain.model.ResolvedEndpoint
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.StreamingSettings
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
import com.lumina.engine.protocol.HostIdleObservation
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.ProtocolEngineFactory
import com.lumina.engine.protocol.RustStreamChannels
import com.lumina.engine.protocol.VideoFrame
import com.lumina.engine.quality.QualityPreset
import com.lumina.engine.rust.RustEngineBridge
import com.lumina.engine.rust.RustStreamMetrics
import com.lumina.engine.rust.RustVideoFrame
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
import com.lumina.ui.viewmodel.session.VIDEO_IDLE_FRESHNESS_MS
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
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * VM-level virtual-time tests for the live video-health side-channel,
 * mirroring the [SessionViewModelCharacterizationTest] stand-in pattern
 * (real Orbit container, in-memory collaborators, scripted engine) with one
 * addition: the engine's frame/metrics/idle flows are the REAL bridge
 * channels ([RustStreamChannels] — real MutableStateFlow metrics plus the
 * never-conflated idle-observation SharedFlow), and the watcher's clock is
 * driven by the test, so every threshold is exercised on virtual time.
 *
 * Contract under test:
 *  - connected + frames → Live;
 *  - connected + IDENTICAL production idle heartbeats (all-zero metrics +
 *    the statement flag — equal StreamMetrics values a StateFlow would
 *    suppress) + one presented frame → IdleButHealthy for as long as they
 *    keep arriving, past the idle-freshness budget (static desktop is NOT
 *    an alarm); going quiet degrades to Interrupted;
 *  - connected + fresh idle statements but NO frame ever presented →
 *    Starting within the grace, then Interrupted — the host's unchanged
 *    desktop does not prove this viewer received a usable image;
 *  - a heartbeat from an OLD session generation does not refresh a
 *    replacement session's health;
 *  - connected + live metrics but no frames and no idle statement past the
 *    threshold → Interrupted (metrics must never rescue the picture);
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

    private fun TestScope.newHarness(native: Boolean = false, streaming: StreamingSettings? = null): Harness {
        // Same detachment as the characterization harness: the VM's long-lived
        // collectors (watcher included) share the test scheduler's virtual
        // clock without being waited on by runTest.
        val vmScope = CoroutineScope(coroutineContext.minusKey(Job) + SupervisorJob())
        val engine = EmittableProtocolEngine(if (native) TransportType.QUIC else TransportType.VNC)
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        LuminaDatabase.Schema.create(driver)
        val vault = CredentialVault(LuminaDatabase(driver))
        val defaults = LuminaConfig().let { if (streaming == null) it else it.copy(streaming = streaming) }
        val configRepository =
            FakeConfigRepository(if (native) defaults.copy(security = defaults.security.copy(e2ee = false)) else defaults)
        val sessionRepository = InMemorySessionRepository()
        val coordinator =
            SessionConnectCoordinator(
                connectToHost =
                ConnectToHostUseCase(
                    configRepository,
                    NegotiateCapabilitiesUseCase(configRepository),
                    if (native) StaticNativeEndpointResolver else StaticVncEndpointResolver,
                ),
                sessionRepository = sessionRepository,
                vncMachineStore = VncMachineStore(sessionRepository, sessionRepository),
                configRepository = configRepository,
                credentialVault = vault,
                hostRepository = NoOpHostRepository(),
                savedHostRepository = com.lumina.ui.testing.MemorySavedHostRepository(),
            )
        val eventBus = DefaultPluginEventBus()
        val logDir = Files.createTempDirectory("lumina-stall-vm-test")
        val clock = AtomicLong(1_000_000)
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
                // e2ee=false VNC fixture: the bridge is never invoked.
                rustBridge = RustEngineBridge(),
                credentialVault = vault,
                parentScope = vmScope,
                receivedFilesHistory = com.lumina.ui.platform.createReceivedFilesHistory(vmScope),
            )
        vm.videoStallNowMs = { clock.get() }
        vm.adaptiveQualityNowMs = { clock.get() }
        return Harness(vm, engine, testScheduler, clock, vmScope)
    }

    private suspend fun Harness.connectAndArm() {
        vm.connect(vncHost, vncProfile)
        awaitState { it.connection.connectionStatus == ConnectionStatus.CONNECTED }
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
    fun identicalIdleHeartbeatsKeepAStaticDesktopHealthyThenQuietDegrades() = runTest {
        val harness = newHarness()
        try {
            harness.connectAndArm()
            // The viewer once received a usable image…
            harness.engine.emitFrame(0)
            withContext(Dispatchers.Default) { delay(50) }
            harness.tick()
            assertEquals(VideoHealth.Live, harness.vm.videoHealth.value)
            // …then the desktop goes static: the host relays the IDENTICAL
            // production heartbeat (all-zero metrics + the flag) every 2 s.
            // Consecutive values are EQUAL, so the real metrics StateFlow
            // suppresses them — only the never-conflated observation events
            // can keep refreshing the receipt stamp. Run PAST the idle
            // freshness budget (10 s) to prove every heartbeat counts.
            val heartbeats = (VIDEO_IDLE_FRESHNESS_MS / VIDEO_HEALTH_WATCH_TICK_MS).toInt() + 3
            repeat(heartbeats) { beat ->
                harness.engine.emitIdleHeartbeat()
                withContext(Dispatchers.Default) { delay(50) }
                harness.tick()
                val frameAgeMs = (beat + 2) * VIDEO_HEALTH_WATCH_TICK_MS
                val expected =
                    if (frameAgeMs <= VIDEO_PRESENTATION_THRESHOLD_MS) VideoHealth.Live else VideoHealth.IdleButHealthy
                assertEquals(
                    expected,
                    harness.vm.videoHealth.value,
                    "Identical heartbeat #${beat + 1} (frame age ${frameAgeMs}ms) must still count as receipt",
                )
            }
            // The host stops relaying (worker died or encodes elsewhere):
            // past the idle freshness the path must not stay idle forever.
            repeat((VIDEO_IDLE_FRESHNESS_MS / VIDEO_HEALTH_WATCH_TICK_MS).toInt() + 1) { harness.tick() }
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
    fun freshIdleStatementsCannotMaskANeverPresentedStream() = runTest {
        val harness = newHarness()
        try {
            harness.connectAndArm()
            // No frame EVER arrives, but the host keeps sending fresh idle
            // statements — first-frame failure trying to hide behind idle.
            repeat((VIDEO_STARTING_GRACE_MS / VIDEO_HEALTH_WATCH_TICK_MS).toInt()) {
                harness.engine.emitIdleHeartbeat()
                withContext(Dispatchers.Default) { delay(50) }
                harness.tick()
                assertEquals(
                    VideoHealth.Starting,
                    harness.vm.videoHealth.value,
                    "The host’s desktop being unchanged does not prove this viewer received a usable image",
                )
            }
            // Two more heartbeat-less ticks cross the 15s grace (14s + 4s)…
            harness.tick()
            harness.tick()
            // …and heartbeats keep flowing past the grace: still Interrupted.
            repeat(2) {
                harness.engine.emitIdleHeartbeat()
                withContext(Dispatchers.Default) { delay(50) }
                harness.tick()
            }
            assertEquals(
                VideoHealth.Interrupted,
                harness.vm.videoHealth.value,
                "A never-presented stream is interrupted once the grace expires, idle statements or not",
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun oldGenerationHeartbeatsDoNotRefreshAReplacementSession() = runTest {
        val harness = newHarness()
        try {
            harness.connectAndArm()
            harness.engine.emitFrame(0)
            withContext(Dispatchers.Default) { delay(50) }
            harness.tick()
            assertEquals(VideoHealth.Live, harness.vm.videoHealth.value)
            harness.engine.emitIdleHeartbeat()
            withContext(Dispatchers.Default) { delay(50) }
            harness.tick()
            // The engine replaces its session (reconnect): new connection
            // token, the old session's pump callbacks now orphaned.
            val oldGeneration = harness.engine.sessionGeneration
            harness.engine.replaceSession()
            harness.tick()
            assertEquals(
                VideoHealth.Starting,
                harness.vm.videoHealth.value,
                "A replacement session re-arms the path: old frames and stamps are void",
            )
            // The orphaned pump keeps relaying the old session's heartbeats —
            // carrying the OLD generation, exactly like a callback that
            // raced the teardown. They must refresh nothing.
            repeat((VIDEO_STARTING_GRACE_MS / VIDEO_HEALTH_WATCH_TICK_MS).toInt() + 1) { beat ->
                harness.engine.emitIdleHeartbeat(sessionGeneration = oldGeneration)
                withContext(Dispatchers.Default) { delay(50) }
                harness.tick()
                val reArmedAgeMs = beat * VIDEO_HEALTH_WATCH_TICK_MS
                val expected =
                    if (reArmedAgeMs <=
                        VIDEO_STARTING_GRACE_MS - VIDEO_HEALTH_WATCH_TICK_MS
                    ) {
                        VideoHealth.Starting
                    } else {
                        VideoHealth.Interrupted
                    }
                assertEquals(
                    expected,
                    harness.vm.videoHealth.value,
                    "Old-generation heartbeat #${beat + 1} must not refresh the replacement session’s health",
                )
            }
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
            harness.awaitState { it.connection.connectionStatus == ConnectionStatus.DISCONNECTED }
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

    /**
     * Scripted engine driving the REAL bridge channels: the metrics
     * MutableStateFlow (which suppresses equal values) and the
     * never-conflated idle-observation SharedFlow, so idle heartbeats travel
     * the production path end to end.
     */
    @Test fun nativeQualityChangesPreserveNegotiatedColorAndLimits() = runTest {
        val harness = newHarness(
            native = true,
            streaming = StreamingSettings(
                wideColorEnabled = true,
                resolutionCap = ResolutionCap.HD_720P,
                frameRateCap = FrameRateCap.FPS_30,
            ),
        )
        try {
            harness.vm.connect("native-fixture", ConnectionProfile(id = "native-fixture", name = "Native", hostId = "native-fixture"))
            harness.awaitState { it.connection.connectionStatus == ConnectionStatus.CONNECTED && it.connection.nativeVideoSession }
            assertEquals(RemotePointerMode.ABSOLUTE, harness.vm.container.stateFlow.value.input.pointerMode)
            harness.vm.setQualityPreset(QualityPreset.LOW_BANDWIDTH)
            withContext(Dispatchers.Default) {
                withTimeout(5_000) { while (harness.engine.streamConfigs.isEmpty()) delay(10) }
            }
            assertEquals(30, harness.engine.streamConfigs.last().maxFps, "Manual preset changes must also preserve the negotiated FPS lock")
            harness.vm.setQualityPreset(QualityPreset.QUALITY)
            withContext(Dispatchers.Default) {
                withTimeout(5_000) { while (harness.engine.streamConfigs.size < 2) delay(10) }
            }
            val request = harness.engine.streamConfigs.last()
            val agreed = harness.engine.negotiated!!.agreed
            assertEquals(ColorSpace.SRGB, request.colorSpace)
            assertEquals(Resolution(1280, 720), request.maxResolution)
            assertEquals(30, request.maxFps)
            assertTrue(request.targetBitrateKbps <= agreed.targetBitrateKbps)
        } finally {
            harness.close()
        }
    }

    /** Distinct, acknowledged samples travel through the production metrics StateFlow. */
    private suspend fun Harness.emitQualitySample(latencyMs: Double, elapsedMs: Long = 1_000) {
        clock.addAndGet(elapsedMs)
        engine.emitMetrics(latencyMs)
        withContext(Dispatchers.Default) {
            withTimeout(5_000) { while (vm.metricsFlow.value.latencyMs != latencyMs) delay(10) }
            // Publication follows adaptive-quality evaluation in the production observer.
        }
    }

    private suspend fun Harness.emitSustainedCongestion() {
        emitQualitySample(600.0)
        emitQualitySample(601.0)
        assertTrue(engine.streamConfigs.isEmpty(), "Two congestion observations must not bypass the evidence window")
        emitQualitySample(602.0)
    }

    @Test fun nativeTransientLatencySpikeDoesNotDowngradeTheStream() = runTest {
        val harness = newHarness(native = true)
        try {
            harness.vm.connect("native-fixture", ConnectionProfile(id = "native-fixture", name = "Native", hostId = "native-fixture"))
            harness.awaitState { it.connection.connectionStatus == ConnectionStatus.CONNECTED && it.connection.nativeVideoSession }
            harness.emitQualitySample(600.0)
            repeat(4) { harness.emitQualitySample(20.0 + it) }
            assertTrue(
                harness.engine.streamConfigs.isEmpty(),
                "An isolated spike followed by healthy samples must keep the negotiated stream",
            )
        } finally {
            harness.close()
        }
    }

    @Test fun nativeAutoQualityKeepsLockedFrameRateUnderDegradedMetrics() = runTest {
        val harness = newHarness(native = true, streaming = StreamingSettings(frameRateLock = true))
        try {
            harness.vm.connect("native-fixture", ConnectionProfile(id = "native-fixture", name = "Native", hostId = "native-fixture"))
            harness.awaitState { it.connection.connectionStatus == ConnectionStatus.CONNECTED && it.connection.nativeVideoSession }
            assertEquals(60, harness.engine.negotiated!!.agreed.maxFps)
            harness.emitSustainedCongestion()
            withContext(Dispatchers.Default) {
                withTimeout(5_000) { while (harness.engine.streamConfigs.isEmpty()) delay(10) }
            }
            val request = harness.engine.streamConfigs.last()
            assertEquals(Resolution(640, 360), request.maxResolution, "AUTO should still reduce picture size")
            assertEquals(60, request.maxFps, "An FPS lock must survive AUTO network degradation")
        } finally {
            harness.close()
        }
    }

    @Test fun nativeAutoQualityCanReduceUnlockedFrameRateUnderDegradedMetrics() = runTest {
        val harness = newHarness(native = true, streaming = StreamingSettings(frameRateLock = false))
        try {
            harness.vm.connect("native-fixture", ConnectionProfile(id = "native-fixture", name = "Native", hostId = "native-fixture"))
            harness.awaitState { it.connection.connectionStatus == ConnectionStatus.CONNECTED && it.connection.nativeVideoSession }
            harness.emitSustainedCongestion()
            withContext(Dispatchers.Default) {
                withTimeout(5_000) { while (harness.engine.streamConfigs.isEmpty()) delay(10) }
            }
            assertEquals(10, harness.engine.streamConfigs.last().maxFps)
        } finally {
            harness.close()
        }
    }

    @Test fun nativeLockedFrameRateHonorsTargetAndHardCap() = runTest {
        for ((target, cap, expected) in listOf(
            Triple(24, FrameRateCap.FPS_30, 24),
            Triple(60, FrameRateCap.FPS_15, 15),
        )) {
            val harness = newHarness(
                native = true,
                streaming = StreamingSettings(targetFps = target, frameRateCap = cap, frameRateLock = true),
            )
            try {
                harness.vm.connect("native-fixture", ConnectionProfile(id = "native-fixture", name = "Native", hostId = "native-fixture"))
                harness.awaitState { it.connection.connectionStatus == ConnectionStatus.CONNECTED && it.connection.nativeVideoSession }
                assertEquals(expected, harness.engine.negotiated!!.agreed.maxFps)
                harness.emitSustainedCongestion()
                withContext(Dispatchers.Default) {
                    withTimeout(5_000) { while (harness.engine.streamConfigs.isEmpty()) delay(10) }
                }
                assertEquals(expected, harness.engine.streamConfigs.last().maxFps)
            } finally {
                harness.close()
            }
        }
    }

    @Test fun nativePresetSelectedBeforeConnectingKeepsLockedFrameRate() = runTest {
        val harness = newHarness(native = true, streaming = StreamingSettings(targetFps = 24, frameRateLock = true))
        try {
            harness.vm.setQualityPreset(QualityPreset.LOW_BANDWIDTH)
            harness.vm.connect("native-fixture", ConnectionProfile(id = "native-fixture", name = "Native", hostId = "native-fixture"))
            harness.awaitState { it.connection.connectionStatus == ConnectionStatus.CONNECTED && it.connection.nativeVideoSession }
            withContext(Dispatchers.Default) {
                withTimeout(5_000) { while (harness.engine.streamConfigs.isEmpty()) delay(10) }
            }
            assertEquals(24, harness.engine.negotiated!!.agreed.maxFps)
            assertEquals(24, harness.engine.streamConfigs.last().maxFps)
        } finally {
            harness.close()
        }
    }

    @Test fun nativePauseDoesNotBecomeAnInterruptionAndResumeStartsFreshGrace() = runTest {
        val harness = newHarness(native = true)
        try {
            harness.vm.connect("native-fixture", ConnectionProfile(id = "native-fixture", name = "Native", hostId = "native-fixture"))
            harness.awaitState { it.connection.connectionStatus == ConnectionStatus.CONNECTED && it.connection.nativeVideoSession }
            assertEquals(true, harness.vm.container.stateFlow.value.companion.companionDeckVisible)
            harness.vm.setDesktopVideoEnabled(false)
            harness.awaitState { !it.video.nativeVideoEnabled && !it.video.nativeVideoChanging }
            repeat((VIDEO_STARTING_GRACE_MS / VIDEO_HEALTH_WATCH_TICK_MS).toInt() + 1) { harness.tick() }
            assertEquals(VideoHealth.Unavailable, harness.vm.videoHealth.value)
            harness.vm.setDesktopVideoEnabled(true)
            harness.awaitState { it.video.nativeVideoEnabled && !it.video.nativeVideoChanging }
            harness.tick()
            assertEquals(VideoHealth.Starting, harness.vm.videoHealth.value)
            assertEquals(listOf(false, true), harness.engine.mediaChanges)
        } finally {
            harness.close()
        }
    }

    @Test fun nativeFailedPausePreservesVideoAndDoesNotDisableDesktopControls() = runTest {
        val harness = newHarness(native = true)
        try {
            harness.vm.connect("native-fixture", ConnectionProfile(id = "native-fixture", name = "Native", hostId = "native-fixture"))
            harness.awaitState { it.connection.connectionStatus == ConnectionStatus.CONNECTED && it.connection.nativeVideoSession }
            harness.engine.mediaFailure = IllegalStateException("Media acknowledgment timed out")
            harness.vm.setDesktopVideoEnabled(false)
            val state = harness.awaitState { it.video.nativeVideoError != null && !it.video.nativeVideoChanging }
            assertEquals(true, state.video.nativeVideoEnabled)
            assertEquals(null, state.companion.companionErrorMessage)
        } finally {
            harness.close()
        }
    }

    @Test fun speakerPlaybackNeverSendsMicrophoneFramesAndMuteStopsPlayback() = runTest {
        val media = SessionMediaServices()
        val engine = EmittableProtocolEngine(TransportType.QUIC)
        try {
            media.setAudioEnabled(true, engine)
            assertEquals(true, media.audioPlaybackEnabled)
            assertEquals(1, engine.audioStarts)
            assertEquals(0, engine.microphoneFrames)
            media.setAudioEnabled(false, engine)
            assertEquals(false, media.audioPlaybackEnabled)
            assertEquals(1, engine.audioStops)
        } finally {
            media.close()
        }
    }

    @Test fun failedSpeakerRequestKeepsPlaybackDisabled() = runTest {
        val media = SessionMediaServices()
        val engine = EmittableProtocolEngine(TransportType.QUIC)
        engine.audioFailure = IllegalStateException("Computer audio unavailable")
        try {
            kotlin.test.assertFailsWith<IllegalStateException> { media.setAudioEnabled(true, engine) }
            assertEquals(false, media.audioPlaybackEnabled)
            assertEquals(0, engine.microphoneFrames)
        } finally {
            media.close()
        }
    }

    @Test fun failedMuteStillStopsLocalSound() = runTest {
        val media = SessionMediaServices()
        val engine = EmittableProtocolEngine(TransportType.QUIC)
        try {
            media.setAudioEnabled(true, engine)
            engine.audioFailure = IllegalStateException("Computer disconnected")
            kotlin.test.assertFailsWith<IllegalStateException> { media.setAudioEnabled(false, engine) }
            assertEquals(false, media.audioPlaybackEnabled)
        } finally {
            media.close()
        }
    }

    private class EmittableProtocolEngine(override val transport: TransportType = TransportType.VNC) : ProtocolEngine {
        private val channels = RustStreamChannels()
        private val generation = AtomicLong(0L)
        private var connected = false

        val mediaChanges = mutableListOf<Boolean>()
        var mediaFailure: Throwable? = null
        override suspend fun setDesktopVideoEnabled(enabled: Boolean): Result<Unit> {
            mediaChanges.add(enabled)
            return mediaFailure?.let { Result.failure(it) } ?: Result.success(Unit)
        }
        override suspend fun fetchDesktopCompanion() = Result.success(
            com.lumina.engine.protocol.DesktopCompanionSnapshot(schema = 1, supported = true, videoEnabled = true),
        )
        override val isConnected: Boolean get() = connected

        /** The connection token heartbeat events must match to be accepted. */
        override val sessionGeneration: Long get() = generation.get()

        fun emitFrame(timestampUs: Long) {
            channels.emitFrame(
                RustVideoFrame(
                    width = 4,
                    height = 4,
                    timestampUs = timestampUs,
                    data = ByteArray(4 * 4 * 4),
                    stride = 16,
                ),
            )
        }

        fun emitMetrics(latencyMs: Double) {
            channels.emitMetrics(
                RustStreamMetrics(
                    latencyMs = latencyMs,
                    fps = 0.0,
                    bitrateKbps = 0.0,
                    packetLoss = 0.0,
                    jitterMs = 0.0,
                ),
                sessionGeneration = generation.get(),
            )
        }

        /**
         * The production idle heartbeat: ALL measurement fields zero plus the
         * statement flag — IDENTICAL on every relay, exactly what a static
         * desktop's host sends every ~2 s. No field is varied to fake
         * distinctness; the real event path carries the receipts.
         */
        fun emitIdleHeartbeat(sessionGeneration: Long = generation.get()) {
            channels.emitMetrics(
                RustStreamMetrics(
                    latencyMs = 0.0,
                    fps = 0.0,
                    bitrateKbps = 0.0,
                    packetLoss = 0.0,
                    jitterMs = 0.0,
                    desktopIdleHealthy = true,
                ),
                sessionGeneration = sessionGeneration,
            )
        }

        /** Replaces the session the way an engine reconnect does: new token, old callbacks orphaned. */
        fun replaceSession() {
            generation.incrementAndGet()
        }

        var negotiated: NegotiatedSession? = null
        val streamConfigs = java.util.concurrent.ConcurrentLinkedQueue<Capability>()
        override suspend fun sendStreamConfig(
            maxWidth: Int,
            maxHeight: Int,
            bitrateKbps: Int,
            maxFps: Int,
            colorSpace: String,
        ): Result<Unit> {
            streamConfigs.add(
                Capability(
                    maxResolution = Resolution(maxWidth, maxHeight),
                    targetBitrateKbps = bitrateKbps,
                    maxFps = maxFps,
                    colorSpace = ColorSpace.valueOf(colorSpace),
                ),
            )
            return Result.success(Unit)
        }
        override suspend fun connect(session: NegotiatedSession): Result<Unit> {
            negotiated = session
            connected = true
            return Result.success(Unit)
        }

        override suspend fun disconnect(): Result<Unit> {
            connected = false
            return Result.success(Unit)
        }

        override fun observeVideoFrames(): Flow<VideoFrame> = channels.videoFrames
        override fun observeMetrics(): Flow<StreamMetrics> = channels.metrics
        override fun observeHostIdle(): Flow<HostIdleObservation> = channels.idleObservations
        override suspend fun sendInputEvent(event: InputEvent): Result<Unit> = Result.success(Unit)
        override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> = Result.success(Unit)
        override suspend fun requestFileTransfer(request: FileTransferRequest): Result<FileTransferHandle> =
            Result.success(FileTransferHandle(id = "test", totalBytes = 0))
        var audioStarts = 0
        var audioStops = 0
        var microphoneFrames = 0
        var audioFailure: Throwable? = null
        override suspend fun startAudio(): Result<Unit> {
            audioStarts++
            return audioFailure?.let { Result.failure(it) } ?: Result.success(Unit)
        }
        override suspend fun stopAudio(): Result<Unit> {
            audioStops++
            return audioFailure?.let { Result.failure(it) } ?: Result.success(Unit)
        }
        override suspend fun sendAudioFrame(frame: AudioFrame): Result<Unit> {
            microphoneFrames++
            return Result.success(Unit)
        }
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

    private object StaticNativeEndpointResolver : HostEndpointResolver {
        override suspend fun resolve(hostId: String, profile: ConnectionProfile): Result<ResolvedEndpoint> =
            Result.success(ResolvedEndpoint(hostAddress = "127.0.0.1:4434", path = ConnectivityPath.MANUAL))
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
            profiles.clear()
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
