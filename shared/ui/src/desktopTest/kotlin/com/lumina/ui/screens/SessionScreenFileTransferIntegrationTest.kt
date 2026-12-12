package com.lumina.ui.screens

import androidx.compose.runtime.SideEffect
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
import com.lumina.domain.security.SessionPermissions
import com.lumina.domain.usecase.NegotiateCapabilitiesUseCase
import com.lumina.engine.files.ReceivedFileSource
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
import com.lumina.engine.protocol.SESSION_TRANSFER_CAPABILITY
import com.lumina.engine.protocol.SWITCH_SIDES_CAPABILITY
import com.lumina.engine.protocol.TransferDirection
import com.lumina.engine.protocol.VideoFrame
import com.lumina.engine.rust.RustEngineBridge
import com.lumina.eventlog.InteractionLogger
import com.lumina.eventlog.JsonlEventLogWriter
import com.lumina.plugins.DefaultPluginEventBus
import com.lumina.plugins.SessionPluginCoordinator
import com.lumina.ui.navigation.LuminaNavHost
import com.lumina.ui.platform.ReceivedFileExportOutcome
import com.lumina.ui.platform.ReceivedFilesHistory
import com.lumina.ui.platform.exportReceivedFileSnapshot
import com.lumina.ui.preview.HostPreviewStore
import com.lumina.ui.res.Res
import com.lumina.ui.res.cancel
import com.lumina.ui.res.common_disconnect
import com.lumina.ui.res.common_more
import com.lumina.ui.res.common_switch_display
import com.lumina.ui.res.common_switch_sides
import com.lumina.ui.res.common_transfer_session
import com.lumina.ui.res.msg_cancelled
import com.lumina.ui.res.msg_complete
import com.lumina.ui.res.pio_file_saved
import com.lumina.ui.res.session_choose_another_file
import com.lumina.ui.res.session_exit_session
import com.lumina.ui.res.session_go_back
import com.lumina.ui.res.session_notifications
import com.lumina.ui.res.session_reconnect
import com.lumina.ui.res.session_save_file
import com.lumina.ui.res.ui_browse_remote_files_91539c
import com.lumina.ui.res.ui_capture_share_3da814
import com.lumina.ui.res.ui_dismiss_transfer_dd5203
import com.lumina.ui.res.ui_file_transfers_d65ed3
import com.lumina.ui.res.ui_message_text_is_hidden_for_this_computer_c11476
import com.lumina.ui.res.ui_no_received_files_260dc5
import com.lumina.ui.res.ui_received_files_0d5314
import com.lumina.ui.res.ui_remote_desktop_video_3d41ec
import com.lumina.ui.res.ui_remove_from_history_5c3f6c
import com.lumina.ui.res.ui_send_file_b6c178
import com.lumina.ui.res.ui_send_image_b6efd3
import com.lumina.ui.res.ui_view_69bd4e
import com.lumina.ui.res.ux_try_again
import com.lumina.ui.testing.l10n
import com.lumina.ui.text.verbatim
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.viewmodel.SessionUiState
import com.lumina.ui.viewmodel.SessionViewModel
import com.lumina.ui.viewmodel.home.HomeNativeSessionRoutingTest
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toPath
import org.koin.compose.KoinIsolatedContext
import org.koin.compose.koinInject
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Actual SessionScreen + Orbit wiring. Native/companion presentation state is injected;
 * the owned protocol interface is in-memory, and no native file/OS export is claimed. */
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class SessionScreenFileTransferIntegrationTest {
    @Test fun legacySessionMenuOffersPeerActionsOnlyAfterExplicitAdvertisement() {
        for (supported in listOf(false, true)) {
            Fixture().use { fixture ->
                fixture.engine.supportsSwitchSides = supported
                fixture.engine.supportsSessionTransfer = supported
                fixture.showShared(native = false)
                fixture.update {
                    it.copy(
                        connection = it.connection.copy(companionMode = false),
                        companion = it.companion.copy(
                            companionDeckVisible = false,
                            companionSnapshot = fixture.engine.snapshot.copy(
                                supported = supported,
                                capabilities = if (supported) listOf(SWITCH_SIDES_CAPABILITY, SESSION_TRANSFER_CAPABILITY) else emptyList(),
                            ),
                        ),
                    )
                }
                fixture.tap(fixture.buttonText(l10n(Res.string.common_more)))
                if (supported) {
                    assertTrue(fixture.buttonsText(l10n(Res.string.common_transfer_session)).isNotEmpty())
                    fixture.tap(fixture.buttonText(l10n(Res.string.common_switch_sides)))
                    fixture.await { fixture.engine.switchSidesCount.get() == 1 }
                } else {
                    assertTrue(fixture.buttonsText(l10n(Res.string.common_switch_sides)).isEmpty())
                    assertTrue(fixture.buttonsText(l10n(Res.string.common_transfer_session)).isEmpty())
                    assertEquals(0, fixture.engine.switchSidesCount.get())
                }
            }
        }
    }

    @Test fun unpluggedDisplayCanBeReplacedFromTheRealNativeAndLegacySessionMenus() {
        for (native in listOf(true, false)) {
            Fixture().use { fixture ->
                fixture.showShared(native)
                fixture.update {
                    it.copy(
                        connection = it.connection.copy(companionMode = false),
                        companion = it.companion.copy(companionDeckVisible = false),
                        display = it.display.copy(
                            displays = listOf(RemoteDisplay(index = 7, width = 1920, height = 1080, name = "Remaining screen")),
                            selectedDisplayIndex = -1,
                            selectedDisplayName = "Unplugged screen",
                        ),
                    )
                }
                fixture.tap(
                    if (native) fixture.buttonNamed(l10n(Res.string.common_more)) else fixture.buttonText(l10n(Res.string.common_more)),
                )
                if (native) fixture.tap(fixture.buttonText(l10n(Res.string.ui_view_69bd4e)))
                fixture.tap(fixture.buttonText(l10n(Res.string.common_switch_display)))
                fixture.tap(fixture.buttonText("Remaining screen"))
                fixture.await { fixture.vm.container.stateFlow.value.display.selectedDisplayIndex == 7 }
                assertEquals(listOf(7), fixture.engine.displaySelections.toList())
                assertEquals("Remaining screen", fixture.vm.container.stateFlow.value.display.selectedDisplayName)
                assertFalse(fixture.vm.container.stateFlow.value.display.displayPickerVisible)
            }
        }
    }

    @Test fun actualDisconnectNavigationKeepsLocalHistoryAndSaveReachableWithoutRemoteAuthority() {
        repeat(3) {
            Fixture(navigation = true).use { fixture ->
                fixture.showShared(native = true)
                fixture.publish(
                    active().copy(
                        direction = TransferDirection.DOWNLOAD,
                        state = FileTransferState.Completed,
                        receivedFileToken = fixture.authorizedToken,
                    ),
                )
                // The real current-owner observer registers an independently validated local receipt.
                // Native EOF authority has separate live/Rust gates; this test exercises actual route retirement.
                fixture.await { fixture.history.entries.value.singleOrNull()?.token == fixture.authorizedToken }
                fixture.tap(fixture.buttonNamed(l10n(Res.string.common_more)))
                fixture.tap(fixture.buttonText(l10n(Res.string.common_disconnect)))
                fixture.await { fixture.vm.container.stateFlow.value.connection.connectionStatus == ConnectionStatus.DISCONNECTED }
                fixture.awaitNoTransientLayers()
                fixture.await { fixture.buttonsNamed("Received files").size == 1 }
                fixture.await { fixture.videoBoundsOrEmpty().isEmpty() }
                assertEquals(1, fixture.history.entries.value.size)
                assertTrue(fixture.videoBoundsOrEmpty().isEmpty(), "The session route and its video have actually left the NavHost")
                fixture.tap(fixture.buttonNamed(l10n(Res.string.ui_received_files_0d5314)))
                assertTrue("Local résumé.txt" in fixture.texts())
                fixture.saveHistoryScreenshot()
                assertTrue(fixture.buttonsText("Save file…").single().config.getOrNull(SemanticsProperties.Disabled) == null)
                fixture.tap(fixture.buttonText(l10n(Res.string.session_save_file)))
                fixture.await { fixture.exportedBytes.size == 1 && fixture.history.exportingTokens.value.isEmpty() }
                assertContentEquals(fixture.expectedBytes, fixture.exportedBytes.single())
                fixture.assertReadersClosedExactlyOnce()
                fixture.await { l10n(Res.string.pio_file_saved) in fixture.texts() }
                fixture.tap(fixture.buttonNamed(l10n(Res.string.ui_remove_from_history_5c3f6c)))
                fixture.await { fixture.history.entries.value.isEmpty() && fixture.forgottenTokens.contains(fixture.authorizedToken) }
                assertTrue(l10n(Res.string.ui_no_received_files_260dc5) in fixture.texts())
                fixture.escape()
                assertTrue(fixture.buttonsNamed("Received files").isEmpty(), "An empty local history adds no permanent Home control")
                assertTrue(fixture.engine.inputs.isEmpty(), "Home file actions do not reach the disconnected engine")
                assertEquals(1, fixture.engine.connectionCount.get(), "Local Save must not reconnect or borrow fresh remote authority")
            }
        }
    }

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
                fixture.tap(fixture.buttonNamed(l10n(Res.string.ui_file_transfers_d65ed3)))
                fixture.awaitTransferDialog()
                fixture.tap(fixture.transferButtonText("Cancel"))
                fixture.await {
                    fixture.vm.container.stateFlow.value.transfers.fileTransfers.single().state == FileTransferState.Cancelling
                }
                assertEquals(listOf("transfer-1"), fixture.engine.cancelled.toList())
                assertTrue(fixture.transferButtonText("Cancel").config.contains(SemanticsProperties.Disabled))
                fixture.tap(fixture.transferButtonText("Cancel"))
                assertEquals(1, fixture.engine.cancelled.size, "Disabled cancellation must not send another command")
                before?.let {
                    assertEquals(it, fixture.videoBounds(), "Opening and updating transfer history reserves no native video space")
                }
                fixture.engine.cancelGate.complete(Unit)
                fixture.await { fixture.vm.container.stateFlow.value.transfers.fileTransfers.single().state == FileTransferState.Cancelled }
                assertTrue(fixture.texts().any { it == l10n(Res.string.msg_cancelled, "notes.txt") })
                fixture.tap(fixture.buttonNamed(l10n(Res.string.ui_dismiss_transfer_dd5203)))
                fixture.await { fixture.vm.container.stateFlow.value.transfers.fileTransfers.isEmpty() }
                // StateFlow publication and the screen's next rendered frame are separate.
                fixture.await { fixture.buttonsNamed("File transfers").isEmpty() }
                assertTrue(fixture.buttonsNamed("File transfers").isEmpty())
                before?.let { assertEquals(it, fixture.videoBounds()) }
                assertTrue(
                    fixture.engine.inputs.isEmpty(),
                    "Local transfer interactions must not leak into remote input: ${fixture.engine.inputs}",
                )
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
                        connection = it.connection.copy(
                            connectionStatus = status,
                            errorMessage = verbatim("Connection interrupted"),
                        ),
                        input = it.input.copy(
                            permissions = SessionPermissions(canFileTransfer = false),
                        ),
                    )
                }
                fixture.tap(fixture.buttonNamed(l10n(Res.string.ui_file_transfers_d65ed3)))
                fixture.awaitTransferDialog()
                assertTrue(l10n(Res.string.msg_complete, "notes.txt") in fixture.texts())
                assertTrue(fixture.transferButtonsText(l10n(Res.string.session_choose_another_file)).isEmpty())
                assertEquals(
                    "received-fixture-local-token",
                    fixture.vm.container.stateFlow.value.transfers.fileTransfers.single().receivedFileToken,
                )
                fixture.escape()
            }
            fixture.tap(fixture.buttonNamed(l10n(Res.string.ui_file_transfers_d65ed3)))
            fixture.awaitTransferDialog()
            fixture.tap(fixture.buttonNamed(l10n(Res.string.ui_dismiss_transfer_dd5203)))
            fixture.await { fixture.vm.container.stateFlow.value.transfers.fileTransfers.isEmpty() }
            assertTrue(fixture.buttonsNamed("File transfers").isEmpty(), "An empty history must leave no reserved panel")
        }
    }

    @Test fun nativeFilesMenuUsesFileAuthorityRatherThanCompanionSupportAndHistoryWorksOffline() {
        Fixture().use { fixture ->
            fixture.showShared(native = true)
            fixture.publish(active().copy(state = FileTransferState.Failed, error = FileTransferFailure.TimedOut))
            fixture.openFileMenu()
            assertFalse(
                fixture.buttonText(l10n(Res.string.ui_send_image_b6efd3)).config.contains(SemanticsProperties.Disabled),
                "Image upload uses file authority, not semantic companion support",
            )
            assertFalse(fixture.buttonText(l10n(Res.string.ui_send_file_b6c178)).config.contains(SemanticsProperties.Disabled))
            assertFalse(fixture.buttonText(l10n(Res.string.ui_browse_remote_files_91539c)).config.contains(SemanticsProperties.Disabled))
            fixture.tap(fixture.buttonText(l10n(Res.string.ui_browse_remote_files_91539c)))
            fixture.await { fixture.vm.container.stateFlow.value.transfers.finderVisible && fixture.engine.directoryCalls.isNotEmpty() }
            runBlocking { fixture.vm.closeRemoteFinder().join() }
            fixture.awaitNoTransientLayers()
            for (status in listOf(ConnectionStatus.CONNECTED, ConnectionStatus.ERROR)) {
                fixture.update {
                    it.copy(
                        connection = it.connection.copy(
                            connectionStatus = status,
                            errorMessage = verbatim("Connection interrupted"),
                        ),
                        input = it.input.copy(
                            permissions = SessionPermissions(canFileTransfer = false),
                        ),
                    )
                }
                fixture.openFileMenu()
                assertTrue(fixture.buttonText(l10n(Res.string.ui_send_image_b6efd3)).config.contains(SemanticsProperties.Disabled))
                assertTrue(fixture.buttonText(l10n(Res.string.ui_send_file_b6c178)).config.contains(SemanticsProperties.Disabled))
                assertTrue(fixture.buttonText(l10n(Res.string.ui_browse_remote_files_91539c)).config.contains(SemanticsProperties.Disabled))
                val history = fixture.buttonText(l10n(Res.string.ui_file_transfers_d65ed3))
                assertFalse(history.config.contains(SemanticsProperties.Disabled), "Local history is not a remote file operation")
                fixture.tap(history)
                fixture.awaitTransferDialog()
                assertTrue(fixture.texts().any { "Transfer timed out" in it })
                if (status == ConnectionStatus.CONNECTED) {
                    val retry = fixture.transferButtonText(l10n(Res.string.session_choose_another_file))
                    assertTrue(retry.config.contains(SemanticsProperties.Disabled), "A retry needs current remote file authority")
                    val previousCalls = fixture.engine.directoryCalls.size
                    fixture.tap(retry)
                    assertEquals(previousCalls, fixture.engine.directoryCalls.size)
                } else {
                    assertTrue(fixture.transferButtonsText(l10n(Res.string.session_choose_another_file)).isEmpty())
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
            val collapsedSummary = fixture.buttonNamed(l10n(Res.string.ui_file_transfers_d65ed3)).boundsInRoot
            val indicator = fixture.buttonNamed(l10n(Res.string.session_notifications))
            assertFalse(
                collapsedSummary.overlaps(indicator.boundsInRoot),
                "The notification header and transfer status need distinct hit areas",
            )
            fixture.tap(indicator)
            repeat(6) { fixture.draw() }
            assertTrue(l10n(Res.string.ui_message_text_is_hidden_for_this_computer_c11476) in fixture.texts())
            val bannerRowBottom = fixture.textBounds("Pop up new ones").maxOf { it.bottom }
            assertTrue(fixture.buttonNamed(l10n(Res.string.ui_file_transfers_d65ed3)).boundsInRoot.top >= bannerRowBottom)
            fixture.tap(fixture.buttonNamed(l10n(Res.string.ui_file_transfers_d65ed3)))
            fixture.awaitTransferDialog()
            assertTrue(
                fixture.transferButtonsText("Cancel").isNotEmpty(),
                "The transfer dialog remains reachable after expanding the inbox",
            )
            assertEquals(videoBefore, fixture.videoBounds())
            assertTrue(fixture.engine.inputs.isEmpty(), "Local status and dialog clicks must not reach the remote desktop")
            fixture.escape()
            fixture.tap(fixture.buttonNamed(l10n(Res.string.session_notifications)))
            repeat(6) { fixture.draw() }
            assertEquals(collapsedSummary, fixture.buttonNamed(l10n(Res.string.ui_file_transfers_d65ed3)).boundsInRoot)
        }
    }

    private fun active() = FileTransferProgress(
        transferId = "transfer-1",
        bytesTransferred = 20,
        totalBytes = 100,
        fileName = "notes.txt",
        canCancel = true,
    )

    @Test
    fun nativeTerminalRecoveryHasOneReasonAndOneReconnectExitPair() {
        val fixture = Fixture()
        try {
            fixture.showShared(native = true)
            val reason = "Screen sharing permission was removed."
            fixture.update {
                it.copy(connection = it.connection.copy(connectionStatus = ConnectionStatus.ERROR, errorMessage = verbatim(reason)))
            }
            fixture.await { fixture.buttonsText(l10n(Res.string.session_reconnect)).size == 1 }
            assertEquals(1, fixture.texts().count { it == reason })
            assertEquals(1, fixture.buttonsText(l10n(Res.string.session_exit_session)).size)
            assertTrue(
                fixture.buttonsText(l10n(Res.string.ux_try_again)).isEmpty(),
                "The screen must not stack a second recovery overlay on the deck",
            )
            assertTrue(fixture.buttonsText(l10n(Res.string.session_go_back)).isEmpty())
        } finally {
            fixture.close()
        }
    }

    private class Fixture(private val navigation: Boolean = false) : AutoCloseable {
        private val parentScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val directory = Files.createTempDirectory("lumina-session-transfer-screen")
        private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        private val config = FakeConfigRepository(LuminaConfig())
        val engine = Engine()
        private val host = "vnc://fixture.local:5900"
        private val profile = ConnectionProfile(id = "fixture", name = "Fixture", hostId = host, vncAuthMode = VncAuthMode.NONE)
        private val repository = Repository(profile)
        val authorizedToken = "controlled-original-receipt"
        val expectedBytes = ByteArray(150_031) { ((it * 37) % 251).toByte() }
        val exportedBytes = ConcurrentLinkedQueue<ByteArray>()
        val forgottenTokens = ConcurrentLinkedQueue<String>()
        private val availableTokens = ConcurrentHashMap.newKeySet<String>().apply { add(authorizedToken) }
        private val openedSources = ConcurrentLinkedQueue<OriginalReceiptSource>()
        val history = ReceivedFilesHistory(
            parentScope = parentScope,
            open = { token ->
                if (token in availableTokens) {
                    Result.success(OriginalReceiptSource(expectedBytes) { token in availableTokens }.also { openedSources.add(it) })
                } else {
                    Result.failure(IllegalStateException("Unavailable controlled receipt"))
                }
            },
            forget = { token ->
                availableTokens.remove(token)
                forgottenTokens.add(token)
                Result.success(Unit)
            },
            export = { source, available ->
                exportReceivedFileSnapshot(
                    source,
                    available,
                    present = { lease ->
                        exportedBytes.add(Files.readAllBytes(java.nio.file.Path.of(lease.path.toString())))
                        Result.success(ReceivedFileExportOutcome.Saved)
                    },
                    directory = directory.resolve("local-exports").toString().toPath(),
                )
            },
        )
        private val homeFixture = if (navigation) runBlocking { HomeNativeSessionRoutingTest().navigationFixture() } else null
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
        private val ownedKoin: org.koin.core.KoinApplication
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
                savedHostRepository = com.lumina.ui.testing.MemorySavedHostRepository(),
            )
            vm = SessionViewModel(
                services = SessionServices(
                    connect = coordinator,
                    media = SessionMediaServices(),
                    input = SessionInputActions(),
                    remoteIo = SessionRemoteIo(),
                ),
                environment = SessionEnvironment(
                    connectivity = Connectivity(),
                    engineFactory = object : ProtocolEngineFactory {
                        override fun create(transport: TransportType, capabilities: Capability): ProtocolEngine = engine
                        override fun supportedTransports() = listOf(TransportType.VNC)
                    },
                    pluginCoordinator = SessionPluginCoordinator(eventBus),
                    rustBridge = RustEngineBridge(),
                ),
                persistence = SessionPersistence(
                    configRepository = config,
                    credentialVault = vault,
                    interactionLogger = logger,
                    receivedFilesHistory = history,
                ),
                parentScope = parentScope,
            )
            // This fixture owns its DI context; composition must never register/reuse a process-global test app.
            ownedKoin = koinApplication {
                modules(
                    module {
                        single<ConfigRepository> { config }
                        single<InteractionLogger> { this@Fixture.logger }
                        single<ReceivedFilesHistory> { history }
                        single<SessionConnectCoordinator> { coordinator }
                        single<SessionViewModel> { vm }
                        single<HostPreviewStore> { HostPreviewStore() }
                    },
                )
            }
            scene = ImageComposeScene(960, 600, Density(1f)) {
                KoinIsolatedContext(ownedKoin) {
                    val composedVm: SessionViewModel = koinInject()
                    val composedHistory: ReceivedFilesHistory = koinInject()
                    val composedCoordinator: SessionConnectCoordinator = koinInject()
                    SideEffect {
                        assertSame(this@Fixture.vm, composedVm, "NavHost must resolve this scene’s session owner")
                        assertSame(history, composedHistory, "Local history must belong to this scene’s injected app owner")
                        assertSame(coordinator, composedCoordinator, "Deep-link preflight must use this scene’s coordinator")
                    }
                    LuminaTheme {
                        if (navigation) {
                            LuminaNavHost(initialDeepLink = host, homeViewModel = homeFixture!!.first)
                        } else {
                            SessionScreen(hostId = host, onDisconnect = {}, viewModel = vm)
                        }
                    }
                }
            }
            try {
                await { vm.container.stateFlow.value.connection.connectionStatus == ConnectionStatus.CONNECTED }
            } catch (failure: Throwable) {
                close()
                throw failure
            }
        }

        fun update(transform: (SessionUiState) -> SessionUiState) {
            runBlocking { vm.intent { reduce { transform(state) } }.join() }
            draw()
        }
        fun showShared(native: Boolean) = update {
            it.copy(
                connection = it.connection.copy(
                    // The in-memory engine connects via a VNC profile. Neither simulated
                    // Lumina deck should inherit VNC's requirement for an SFTP sidecar.
                    isVncSession = false,
                    nativeVideoSession = native,
                    companionMode = !native,
                    // No endpoint is given to the optional Sunshine probe: this fixture performs no network I/O.
                    resolvedEndpoint = null,
                ),
                companion = it.companion.copy(
                    companionDeckVisible = !native,
                    companionSnapshot = engine.snapshot,
                    companionErrorMessage = null,
                ),
                video = it.video.copy(
                    nativeVideoEnabled = true,
                ),
            )
        }
        fun publish(transfer: FileTransferProgress) {
            engine.transfers.value = listOf(transfer)
            await {
                vm.container.stateFlow.value.transfers.fileTransfers.any {
                    it.transferId == transfer.transferId &&
                        it.state == transfer.state
                }
            }
        }
        fun assertReadersClosedExactlyOnce() {
            assertTrue(openedSources.size >= 2, "Validation and Save open independent receipt readers")
            assertTrue(openedSources.all { it.closeCount.get() == 1 }, "Each acquired descriptor closes exactly once")
        }
        fun draw() {
            repeat(4) {
                Snapshot.sendApplyNotifications()
                frameTime += 16_666_667L
                scene.render(frameTime).close()
            }
        }
        fun saveHistoryScreenshot() {
            // Capture after the shared dialog's entrance animation has settled.
            repeat(4) { draw() }
            System.getenv("LUMINA_RECEIVED_HISTORY_SCREENSHOT_DIR")?.let { destination ->
                val output = java.nio.file.Path.of(destination)
                Files.createDirectories(output)
                scene.render(frameTime).use { image ->
                    Files.write(output.resolve("received-history-after-navigation.png"), image.encodeToData()!!.bytes)
                }
            }
        }
        fun await(predicate: () -> Boolean) {
            val deadline = System.nanoTime() + 10_000_000_000L
            while (!predicate()) {
                check(System.nanoTime() < deadline) {
                    "Timed out waiting for in-memory screen state: status=${vm.container.stateFlow.value.connection.connectionStatus}, " +
                        "connections=${engine.connectionCount.get()}, text=${texts()}"
                }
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
                owner.any {
                    it.config.getOrNull(SemanticsProperties.Text)?.any { text ->
                        text.text ==
                            l10n(Res.string.ui_file_transfers_d65ed3)
                    } ==
                        true
                } &&
                    owner.any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.cancel)) == true }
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
                    it.config.getOrNull(
                        SemanticsProperties.ContentDescription,
                    )?.contains(l10n(Res.string.ui_remote_desktop_video_3d41ec)) ==
                        true
                }
        }
        fun textBounds(label: String): List<Rect> = nodes().filter {
            it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true
        }.map { it.boundsInRoot }
        fun videoBounds(): List<Rect> = nodes().filter {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.ui_remote_desktop_video_3d41ec)) == true
        }.map { it.boundsInRoot }.also { assertTrue(it.isNotEmpty(), "The real screen must mount video") }
        fun videoBoundsOrEmpty(): List<Rect> = nodes().filter {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.ui_remote_desktop_video_3d41ec)) == true
        }.map { it.boundsInRoot }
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
            tap(buttonNamed(l10n(Res.string.common_more)))
            tap(buttonText(l10n(Res.string.ui_capture_share_3da814)))
            val sendFile = l10n(Res.string.ui_send_file_b6c178)
            val browseFiles = l10n(Res.string.ui_browse_remote_files_91539c)
            await { buttonsText(sendFile).size == 1 && buttonsText(browseFiles).size == 1 }
        }
        override fun close() {
            scene.close()
            ownedKoin.close()
            vm.close()
            runBlocking {
                history.close().join()
                homeFixture?.second?.invoke()
            }
            parentScope.cancel()
            driver.close()
            directory.toFile().deleteRecursively()
        }
    }

    /** Controlled receipt capability; no native filesystem authority is claimed by this UI fixture. */
    private class OriginalReceiptSource(private val bytes: ByteArray, private val available: () -> Boolean) : ReceivedFileSource {
        override val name = "Local résumé.txt"
        override val size = bytes.size.toLong()
        private var offset = 0
        val closeCount = AtomicInteger()
        override fun readChunk(maxBytes: Int): ByteArray {
            validate()
            val end = minOf(bytes.size, offset + maxBytes)
            return bytes.copyOfRange(offset, end).also { offset = end }
        }
        override fun validate() {
            check(closeCount.get() == 0 && available())
        }
        override fun close() {
            closeCount.incrementAndGet()
        }
    }

    private class Engine : ProtocolEngine {
        override var supportsSwitchSides = false
        override var supportsSessionTransfer = false
        val switchSidesCount = AtomicInteger()
        override val transport = TransportType.VNC
        private var connected = false
        val connectionCount = AtomicInteger()
        override val isConnected get() = connected
        val transfers = MutableStateFlow<List<FileTransferProgress>>(emptyList())
        val cancelled = ConcurrentLinkedQueue<String>()
        val inputs = ConcurrentLinkedQueue<InputEvent>()
        val directoryCalls = ConcurrentLinkedQueue<String>()
        val displaySelections = ConcurrentLinkedQueue<Int>()
        val cancelGate = CompletableDeferred<Unit>()
        var snapshot = DesktopCompanionSnapshot(schema = 1, supported = false, videoEnabled = false, generation = 1)
        override suspend fun connect(session: NegotiatedSession): Result<Unit> {
            connectionCount.incrementAndGet()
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
        override suspend fun requestSwitchSides(): Result<Unit> {
            switchSidesCount.incrementAndGet()
            return Result.success(Unit)
        }
        override suspend fun selectDisplay(index: Int): Result<Unit> {
            displaySelections.add(index)
            return Result.success(Unit)
        }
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
        override suspend fun saveMachineAtomic(
            profile: ConnectionProfile,
            host: RemoteHost?,
            vncPassword: String?,
            sshPassword: String?,
            rdpPassword: String?,
        ) = Unit
        override suspend fun deleteMachineCascade(hostId: String) = Unit
        override suspend fun profileForHostId(hostId: String) = profile.takeIf { it.hostId == hostId }
    }
}
