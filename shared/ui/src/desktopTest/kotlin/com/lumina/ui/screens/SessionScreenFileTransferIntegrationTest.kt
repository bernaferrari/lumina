package com.lumina.ui.screens

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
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
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.repository.MachineLifecycleRepository
import com.lumina.domain.repository.SessionRepository
import com.lumina.domain.security.CredentialVault
import com.lumina.domain.security.SessionPermissions
import com.lumina.domain.usecase.NegotiateCapabilitiesUseCase
import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.ClipboardPayload
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.FileTransferFailure
import com.lumina.engine.protocol.FileTransferHandle
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.FileTransferRequest
import com.lumina.engine.protocol.FileTransferState
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.ProtocolEngineFactory
import com.lumina.engine.protocol.RemoteDirectoryListing
import com.lumina.engine.protocol.TransferDirection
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
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.viewmodel.SessionUiState
import com.lumina.ui.viewmodel.SessionViewModel
import com.lumina.ui.viewmodel.session.FakeConfigRepository
import com.lumina.ui.viewmodel.session.NoOpHostRepository
import com.lumina.ui.viewmodel.session.SessionConnectCoordinator
import com.lumina.ui.viewmodel.session.SessionInputActions
import com.lumina.ui.viewmodel.session.SessionMediaServices
import com.lumina.ui.viewmodel.session.SessionRemoteIo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.koin.compose.KoinApplication
import org.koin.dsl.module
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Actual SessionScreen + Orbit wiring. Native/companion presentation state is injected;
 * the owned protocol interface is in-memory, and no native file/OS export is claimed. */
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class SessionScreenFileTransferIntegrationTest {
    @Test fun nativeAndCompanionTransferHistoryCancelThroughTheRealScreenWithoutMovingVideo() {
        for (native in listOf(true, false)) {
            Fixture().use { fixture ->
                fixture.showShared(native)
                fixture.publish(active())
                val before = if (native) {
                    fixture.awaitNativePicture()
                    fixture.videoBounds()
                } else {
                    // This companion fixture has no Sunshine stream. Do not invent a live video surface.
                    null
                }
                fixture.tap(fixture.buttonNamed("File transfers"))
                fixture.awaitTransferDialog()
                fixture.tap(fixture.transferButtonText("Cancel"))
                fixture.await { fixture.vm.container.stateFlow.value.fileTransfers.single().state == FileTransferState.Cancelling }
                assertEquals(listOf("transfer-1"), fixture.engine.cancelled.toList())
                assertTrue(fixture.transferButtonText("Cancel").config.contains(SemanticsProperties.Disabled))
                fixture.tap(fixture.transferButtonText("Cancel"))
                assertEquals(1, fixture.engine.cancelled.size, "Disabled cancellation must not send another command")
                before?.let {
                    assertEquals(it, fixture.videoBounds(), "Opening and updating transfer history reserves no native video space")
                }
                fixture.engine.cancelGate.complete(Unit)
                fixture.await { fixture.vm.container.stateFlow.value.fileTransfers.single().state == FileTransferState.Cancelled }
                assertTrue(fixture.texts().any { it == "notes.txt · Cancelled" })
                fixture.tap(fixture.buttonNamed("Dismiss transfer"))
                fixture.await { fixture.vm.container.stateFlow.value.fileTransfers.isEmpty() }
                assertTrue(fixture.buttonsNamed("File transfers").isEmpty())
                before?.let { assertEquals(it, fixture.videoBounds()) }
                assertTrue(fixture.engine.inputs.isEmpty(), "Local transfer interactions must not leak into remote input")
            }
        }
    }

    @Test fun completedLocalHistoryRemainsReachableAcrossRecoveryAndDeniedRemoteFileAccess() {
        Fixture().use { fixture ->
            fixture.showShared(native = true)
            fixture.publish(
                active().copy(
                    direction = TransferDirection.DOWNLOAD,
                    state = FileTransferState.Completed,
                    receivedFileToken = "received-fixture-local-token",
                ),
            )
            for (status in listOf(ConnectionStatus.RECONNECTING, ConnectionStatus.ERROR, ConnectionStatus.DISCONNECTED)) {
                fixture.update {
                    it.copy(
                        connectionStatus = status,
                        errorMessage = "Connection interrupted",
                        permissions = SessionPermissions(canFileTransfer = false),
                    )
                }
                fixture.tap(fixture.buttonNamed("File transfers"))
                fixture.awaitTransferDialog()
                assertTrue("notes.txt · Complete" in fixture.texts())
                assertTrue(fixture.transferButtonsText("Try again").isEmpty())
                assertEquals("received-fixture-local-token", fixture.vm.container.stateFlow.value.fileTransfers.single().receivedFileToken)
                fixture.escape()
            }
            fixture.tap(fixture.buttonNamed("File transfers"))
            fixture.awaitTransferDialog()
            fixture.tap(fixture.buttonNamed("Dismiss transfer"))
            fixture.await { fixture.vm.container.stateFlow.value.fileTransfers.isEmpty() }
            assertTrue(fixture.buttonsNamed("File transfers").isEmpty(), "An empty history must leave no reserved panel")
        }
    }

    @Test fun nativeFilesMenuUsesFileAuthorityRatherThanCompanionSupportAndHistoryWorksOffline() {
        Fixture().use { fixture ->
            fixture.showShared(native = true)
            fixture.publish(active().copy(state = FileTransferState.Failed, error = FileTransferFailure.TimedOut))
            fixture.openFileMenu()
            assertFalse(
                fixture.buttonText("Send image…").config.contains(SemanticsProperties.Disabled),
                "Image upload uses file authority, not semantic companion support",
            )
            assertFalse(fixture.buttonText("Send file…").config.contains(SemanticsProperties.Disabled))
            assertFalse(fixture.buttonText("Browse remote files").config.contains(SemanticsProperties.Disabled))
            fixture.tap(fixture.buttonText("Browse remote files"))
            fixture.await { fixture.vm.container.stateFlow.value.finderVisible && fixture.engine.directoryCalls.isNotEmpty() }
            runBlocking { fixture.vm.closeRemoteFinder().join() }
            fixture.awaitNoTransientLayers()
            for (status in listOf(ConnectionStatus.CONNECTED, ConnectionStatus.ERROR)) {
                fixture.update {
                    it.copy(
                        connectionStatus = status,
                        errorMessage = "Connection interrupted",
                        permissions = SessionPermissions(canFileTransfer = false),
                    )
                }
                fixture.openFileMenu()
                assertTrue(fixture.buttonText("Send image…").config.contains(SemanticsProperties.Disabled))
                assertTrue(fixture.buttonText("Send file…").config.contains(SemanticsProperties.Disabled))
                assertTrue(fixture.buttonText("Browse remote files").config.contains(SemanticsProperties.Disabled))
                val history = fixture.buttonText("File transfers")
                assertFalse(history.config.contains(SemanticsProperties.Disabled), "Local history is not a remote file operation")
                fixture.tap(history)
                fixture.awaitTransferDialog()
                assertTrue(fixture.texts().any { "Transfer timed out" in it })
                if (status == ConnectionStatus.CONNECTED) {
                    val retry = fixture.transferButtonText("Try again")
                    assertTrue(retry.config.contains(SemanticsProperties.Disabled), "A retry needs current remote file authority")
                    val previousCalls = fixture.engine.directoryCalls.size
                    fixture.tap(retry)
                    assertEquals(previousCalls, fixture.engine.directoryCalls.size)
                } else {
                    assertTrue(fixture.transferButtonsText("Try again").isEmpty())
                }
                fixture.escape()
            }
        }
    }

    @Test
    fun nativeTransferSummaryStacksAfterTheClickableNotificationInbox() {
        Fixture().use { fixture ->
            fixture.engine.snapshot = fixture.engine.snapshot.copy(
                supported = true,
                notificationsAvailable = true,
                notifications = emptyList(),
            )
            fixture.showShared(native = true)
            fixture.publish(active())
            fixture.awaitNativePicture()
            val videoBefore = fixture.videoBounds()
            val collapsedSummary = fixture.buttonNamed("File transfers").boundsInRoot
            val indicator = fixture.buttonNamed("Notifications")
            assertTrue(collapsedSummary.top >= indicator.boundsInRoot.bottom, "Both status targets need distinct hit areas")
            fixture.tap(indicator)
            repeat(6) { fixture.draw() }
            assertTrue("Notification content is off for this computer." in fixture.texts())
            val bannerRowBottom = fixture.textBounds("Banner popups").maxOf { it.bottom }
            assertTrue(fixture.buttonNamed("File transfers").boundsInRoot.top >= bannerRowBottom)
            fixture.tap(fixture.buttonNamed("File transfers"))
            fixture.awaitTransferDialog()
            assertTrue(
                fixture.transferButtonsText("Cancel").isNotEmpty(),
                "The transfer dialog remains reachable after expanding the inbox",
            )
            assertEquals(videoBefore, fixture.videoBounds())
            assertTrue(fixture.engine.inputs.isEmpty(), "Local status and dialog clicks must not reach the remote desktop")
            fixture.escape()
            fixture.tap(fixture.buttonNamed("Notifications"))
            repeat(6) { fixture.draw() }
            assertEquals(collapsedSummary, fixture.buttonNamed("File transfers").boundsInRoot)
        }
    }

    private fun active() = FileTransferProgress(
        transferId = "transfer-1",
        bytesTransferred = 20,
        totalBytes = 100,
        fileName = "notes.txt",
        canCancel = true,
    )

    private class Fixture : AutoCloseable {
        private val parentScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val directory = Files.createTempDirectory("lumina-session-transfer-screen")
        private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        private val config = FakeConfigRepository(LuminaConfig())
        val engine = Engine()
        private val host = "vnc://fixture.local:5900"
        private val profile = ConnectionProfile(id = "fixture", name = "Fixture", hostId = host, vncAuthMode = VncAuthMode.NONE)
        private val repository = Repository(profile)
        private val eventBus = DefaultPluginEventBus()
        private val logger = InteractionLogger(
            JsonlEventLogWriter(directory.resolve("events.jsonl").toString()),
            config,
            eventBus,
            parentScope,
        )
        private val vault: CredentialVault
        val vm: SessionViewModel
        private val scene: ImageComposeScene
        private var frameTime = System.nanoTime()

        init {
            LuminaDatabase.Schema.create(driver)
            vault = CredentialVault(LuminaDatabase(driver))
            val coordinator = SessionConnectCoordinator(
                connectToHost = ConnectToHostUseCase(
                    config,
                    NegotiateCapabilitiesUseCase(config),
                    object : HostEndpointResolver {
                        override suspend fun resolve(hostId: String, profile: ConnectionProfile) =
                            Result.success(ResolvedEndpoint(hostAddress = host, path = ConnectivityPath.MANUAL))
                    },
                ),
                sessionRepository = repository,
                vncMachineStore = VncMachineStore(repository, repository),
                configRepository = config,
                credentialVault = vault,
                hostRepository = NoOpHostRepository(),
            )
            vm = SessionViewModel(
                sessionConnect = coordinator,
                sessionMedia = SessionMediaServices(),
                sessionInput = SessionInputActions(),
                sessionRemoteIo = SessionRemoteIo(),
                connectivity = Connectivity(),
                engineFactory = object : ProtocolEngineFactory {
                    override fun create(transport: TransportType, capabilities: Capability): ProtocolEngine = engine
                    override fun supportedTransports() = listOf(TransportType.VNC)
                },
                pluginCoordinator = SessionPluginCoordinator(DefaultPluginRegistry(UnusedPlugins, BuiltinPluginLoader(eventBus)), eventBus),
                configRepository = config,
                hostPreviewStore = HostPreviewStore(),
                interactionLogger = logger,
                rustBridge = RustEngineBridge(),
                credentialVault = vault,
                parentScope = parentScope,
            )
            scene = ImageComposeScene(960, 600, Density(1f)) {
                KoinApplication(application = {
                    modules(
                        module {
                            single<ConfigRepository> { config }
                            single<InteractionLogger> { this@Fixture.logger }
                        },
                    )
                }) {
                    LuminaTheme { SessionScreen(hostId = host, onDisconnect = {}, viewModel = vm) }
                }
            }
            await { vm.container.stateFlow.value.connectionStatus == ConnectionStatus.CONNECTED }
        }

        fun update(transform: (SessionUiState) -> SessionUiState) {
            runBlocking { vm.intent { reduce { transform(state) } }.join() }
            draw()
        }
        fun showShared(native: Boolean) = update {
            it.copy(
                nativeVideoSession = native,
                nativeVideoEnabled = true,
                companionMode = !native,
                companionDeckVisible = !native,
                companionSnapshot = engine.snapshot,
                companionErrorMessage = null,
                // No endpoint is given to the optional Sunshine probe: this fixture performs no network I/O.
                resolvedEndpoint = null,
            )
        }
        fun publish(transfer: FileTransferProgress) {
            engine.transfers.value = listOf(transfer)
            await { vm.container.stateFlow.value.fileTransfers.any { it.transferId == transfer.transferId && it.state == transfer.state } }
        }
        fun draw() {
            repeat(4) {
                Snapshot.sendApplyNotifications()
                frameTime += 16_666_667L
                scene.render(frameTime).close()
            }
        }
        fun await(predicate: () -> Boolean) {
            val deadline = System.nanoTime() + 10_000_000_000L
            while (!predicate()) {
                check(System.nanoTime() < deadline) { "Timed out waiting for in-memory screen state" }
                draw()
                Thread.sleep(5)
            }
            draw()
        }
        private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
        private fun nodes() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
        fun texts() = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
        fun buttonsNamed(label: String) = nodes().filter { node ->
            node.config.getOrNull(SemanticsActions.OnClick) != null &&
                descendants(node).any {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
                }
        }
        fun buttonsText(label: String) = nodes().filter { node ->
            node.config.getOrNull(SemanticsActions.OnClick) != null &&
                descendants(node).any {
                    it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true
                }
        }
        fun buttonNamed(label: String): SemanticsNode {
            await { buttonsNamed(label).size == 1 }
            return buttonsNamed(label).single()
        }
        fun buttonText(label: String): SemanticsNode {
            await { buttonsText(label).size == 1 }
            return buttonsText(label).single()
        }
        private fun transferDialogNodes(): List<SemanticsNode> = scene.semanticsOwners
            .map { descendants(it.rootSemanticsNode) }
            .singleOrNull { owner ->
                owner.any { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "File transfers" } == true } &&
                    owner.any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Cancel") == true }
            }.orEmpty()
        fun awaitTransferDialog() = await { transferDialogNodes().isNotEmpty() }
        fun transferButtonsText(label: String) = transferDialogNodes().filter { node ->
            node.config.getOrNull(SemanticsActions.OnClick) != null &&
                descendants(node).any {
                    it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true
                }
        }
        fun transferButtonText(label: String): SemanticsNode {
            await { transferButtonsText(label).size == 1 }
            return transferButtonsText(label).single()
        }
        fun awaitNoTransientLayers() = await { scene.semanticsOwners.size == 1 }
        fun awaitNativePicture() = await {
            vm.frameFlow.value != null &&
                nodes().any {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Remote desktop video") == true
                }
        }
        fun textBounds(label: String): List<Rect> = nodes().filter {
            it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true
        }.map { it.boundsInRoot }
        fun videoBounds(): List<Rect> = nodes().filter {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Remote desktop video") == true
        }.map { it.boundsInRoot }.also { assertTrue(it.isNotEmpty(), "The real screen must mount video") }
        fun tap(node: SemanticsNode) {
            val point = node.boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Press, point, type = PointerType.Mouse)
            scene.sendPointerEvent(PointerEventType.Release, point, type = PointerType.Mouse)
            draw()
        }
        fun escape() {
            scene.sendKeyEvent(KeyEvent(Key.Escape, KeyEventType.KeyDown))
            scene.sendKeyEvent(KeyEvent(Key.Escape, KeyEventType.KeyUp))
            awaitNoTransientLayers()
        }
        fun openFileMenu() {
            awaitNoTransientLayers()
            tap(buttonNamed("More"))
            tap(buttonText("Capture & share"))
            await { buttonsText("Send file…").size == 1 && buttonsText("Browse remote files").size == 1 }
        }
        override fun close() {
            scene.close()
            vm.close()
            parentScope.cancel()
            driver.close()
            directory.toFile().deleteRecursively()
        }
    }

    private class Engine : ProtocolEngine {
        override val transport = TransportType.VNC
        private var connected = false
        override val isConnected get() = connected
        val transfers = MutableStateFlow<List<FileTransferProgress>>(emptyList())
        val cancelled = ConcurrentLinkedQueue<String>()
        val inputs = ConcurrentLinkedQueue<InputEvent>()
        val directoryCalls = ConcurrentLinkedQueue<String>()
        val cancelGate = CompletableDeferred<Unit>()
        var snapshot = DesktopCompanionSnapshot(schema = 1, supported = false, videoEnabled = false, generation = 1)
        override suspend fun connect(session: NegotiatedSession): Result<Unit> {
            connected = true
            return Result.success(Unit)
        }
        override suspend fun disconnect(): Result<Unit> {
            connected = false
            return Result.success(Unit)
        }
        private val frames = MutableStateFlow(VideoFrame(4, 4, 1, ByteArray(64) { 255.toByte() }, 16))
        override fun observeVideoFrames(): Flow<VideoFrame> = frames
        override fun observeMetrics(): Flow<StreamMetrics> = emptyFlow()
        override fun observeFileTransfers(): Flow<List<FileTransferProgress>> = transfers
        override suspend fun fetchDesktopCompanion() = Result.success(snapshot)
        override suspend fun sendInputEvent(event: InputEvent): Result<Unit> {
            inputs.add(event)
            return Result.success(Unit)
        }
        override suspend fun sendClipboard(data: ClipboardPayload) = Result.success(Unit)
        override suspend fun requestFileTransfer(request: FileTransferRequest) = Result.success(FileTransferHandle("new", 100))
        override suspend fun cancelFileTransfer(transferId: String): Result<Unit> {
            cancelled.add(transferId)
            cancelGate.await()
            transfers.value = transfers.value.map { if (it.transferId == transferId) it.copy(state = FileTransferState.Cancelled) else it }
            return Result.success(Unit)
        }
        override suspend fun listRemoteDirectory(path: String): Result<RemoteDirectoryListing> {
            directoryCalls.add(path)
            return Result.success(RemoteDirectoryListing(currentPath = path.ifBlank { "/fixture" }))
        }
        override suspend fun startAudio() = Result.success(Unit)
        override suspend fun stopAudio() = Result.success(Unit)
        override suspend fun sendAudioFrame(frame: AudioFrame) = Result.success(Unit)
    }

    private class Connectivity : ConnectivityManager {
        override fun observeConnectionState(): Flow<ConnectionState> = MutableStateFlow(ConnectionState())
        override suspend fun discoverHosts(forceLocalDiscovery: Boolean, localOnly: Boolean): List<RemoteHost> = emptyList()
        override suspend fun connectP2P(hostId: String) =
            P2PSession(sessionId = "fixture", localEndpoint = "local", remoteEndpoint = "remote")
        override suspend fun connectViaRelay(hostId: String, relayUrl: String) =
            RelaySession(sessionId = "fixture", relayUrl = relayUrl, token = "token")
        override suspend fun enableTailscale() = Result.success(Unit)
        override suspend fun enableWireGuard(config: String) = Result.success(Unit)
    }
    private class Repository(private val profile: ConnectionProfile) :
        SessionRepository,
        MachineLifecycleRepository {
        override fun observeActiveSession(): Flow<NegotiatedSession?> = MutableStateFlow(null)
        override fun observeMetrics(): Flow<StreamMetrics> = MutableStateFlow(StreamMetrics())
        override suspend fun getProfiles() = listOf(profile)
        override suspend fun saveProfile(profile: ConnectionProfile) = Unit
        override suspend fun deleteProfile(id: String) = Unit
        override suspend fun saveMachineAtomic(profile: ConnectionProfile, host: RemoteHost?, vncPassword: String?, sshPassword: String?) =
            Unit
        override suspend fun deleteMachineCascade(hostId: String) = Unit
        override suspend fun profileForHostId(hostId: String) = profile.takeIf { it.hostId == hostId }
    }
    private object UnusedPlugins : PluginLoader {
        override suspend fun load(metadata: PluginMetadata, bytes: ByteArray): LuminaPlugin = error("No dynamic plugins in UI fixture")
        override suspend fun unload(pluginId: String) = Unit
        override fun loadedPlugins(): List<PluginMetadata> = emptyList()
    }
}
