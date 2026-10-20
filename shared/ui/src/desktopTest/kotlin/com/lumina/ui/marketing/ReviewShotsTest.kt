package com.lumina.ui.marketing

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.Platform
import com.lumina.domain.repository.ConfigRepository
import com.lumina.eventlog.InteractionLogger
import com.lumina.eventlog.JsonlEventLogWriter
import com.lumina.eventlog.RuntimeHealthRecorder
import com.lumina.plugins.DefaultPluginEventBus
import com.lumina.ui.navigation.LocalNativeNavigation
import com.lumina.ui.navigation.NativeNavigation
import com.lumina.ui.platform.SavedComputersAddPlacement
import com.lumina.ui.res.Res
import com.lumina.ui.res.add_setup
import com.lumina.ui.res.add_setup_terminal
import com.lumina.ui.res.common_qr_code
import com.lumina.ui.res.session_keyboard
import com.lumina.ui.res.session_trackpad
import com.lumina.ui.screens.SettingsPage
import com.lumina.ui.screens.SettingsScreen
import com.lumina.ui.testing.l10n
import com.lumina.ui.text.verbatim
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.theme.omarchyWebsiteTheme
import com.lumina.ui.viewmodel.HomeViewModel
import com.lumina.ui.viewmodel.home.HomeNativeSessionRoutingTest
import com.lumina.ui.viewmodel.session.FakeConfigRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.koin.compose.KoinIsolatedContext
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import java.io.File
import java.nio.file.Files
import kotlin.test.Test

/**
 * Renders every screen and dialog Lumina has, desktop and phone, for design review.
 * Does nothing unless `LUMINA_REVIEW_SHOTS` names an output directory.
 */
@OptIn(ExperimentalComposeUiApi::class)
class ReviewShotsTest {
    private val out = System.getenv("LUMINA_REVIEW_SHOTS")?.let(::File)
    private val scale = 2f
    private val failures = mutableListOf<String>()

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun SemanticsNode.hasLabel(value: String) = config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true ||
        config.getOrNull(SemanticsProperties.ContentDescription)?.contains(value) == true

    private fun ImageComposeScene.click(label: String) {
        val node = nodes().firstOrNull { it.hasLabel(label) && it.config.getOrNull(SemanticsActions.OnClick) != null }
            ?: nodes().first { n -> n.config.getOrNull(SemanticsActions.OnClick) != null && descendants(n).any { it.hasLabel(label) } }
        node.config[SemanticsActions.OnClick].action!!.invoke()
        settle()
    }

    private fun ImageComposeScene.type(text: String) {
        nodes().first { it.config.getOrNull(SemanticsActions.SetText) != null }
            .config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(text))
        settle()
    }

    private var clock = 0L
    private fun ImageComposeScene.settle() {
        repeat(40) {
            Snapshot.sendApplyNotifications()
            clock += 50_000_000L
            render(clock).close()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val config: ConfigRepository = FakeConfigRepository(LuminaConfig())
    private val logger = InteractionLogger(
        JsonlEventLogWriter(Files.createTempFile("review", ".jsonl").toString()),
        config,
        DefaultPluginEventBus(),
        scope,
    )

    private fun shot(
        name: String,
        width: Int,
        height: Int,
        theme: String = "tokyo-night",
        vm: HomeViewModel? = null,
        touch: Boolean = width < 600,
        actions: ImageComposeScene.() -> Unit = {},
        content: @Composable () -> Unit,
    ) {
        val dir = out ?: return
        dir.mkdirs()
        com.lumina.ui.platform.desktopTouchPreview = touch
        // "-iphone" renders show the iOS sheet; every other phone render shows Android's.
        com.lumina.ui.platform.desktopSheetStylePreview = if (name.endsWith("-iphone")) {
            com.lumina.ui.platform.ModalSheetStyle.Cupertino
        } else {
            com.lumina.ui.platform.ModalSheetStyle.Material
        }
        val koin = koinApplication {
            modules(
                module {
                    single<ConfigRepository> { this@ReviewShotsTest.config }
                    single<InteractionLogger> { this@ReviewShotsTest.logger }
                    single { RuntimeHealthRecorder(Files.createTempFile("health", ".json").toString()) }
                    if (vm != null) single<HomeViewModel> { vm }
                    single { com.lumina.ui.preview.HostPreviewStore() }
                    single {
                        com.lumina.ui.platform.ReceivedFilesHistory(
                            scope,
                            { Result.failure(IllegalStateException("none")) },
                            { Result.success(Unit) },
                            { _, _ -> Result.failure(IllegalStateException("none")) },
                        )
                    }
                },
            )
        }
        val scene = ImageComposeScene((width * scale).toInt(), (height * scale).toInt(), Density(scale)) {
            KoinIsolatedContext(koin) {
                LuminaTheme(colorSchemeOverride = omarchyWebsiteTheme("omarchy:$theme")!!.colorScheme()) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) { content() }
                }
            }
        }
        try {
            scene.settle()
            scene.actions()
            clock += 1_000_000_000L
            File(dir, "$name.png").writeBytes(scene.render(clock).encodeToData()!!.bytes)
        } catch (error: Throwable) {
            failures += "$name: $error"
        } finally {
            scene.close()
            com.lumina.ui.platform.desktopTouchPreview = false
            com.lumina.ui.platform.desktopSheetStylePreview = com.lumina.ui.platform.ModalSheetStyle.Material
        }
    }

    /** Desktop and Android phone; [iphone] adds the iOS phone too, for anything that rises as a sheet. */
    private fun sizes(name: String, iphone: Boolean = false, block: (String, Int, Int) -> Unit) {
        block("$name-desktop", 1100, 760)
        block("$name-phone", 390, 844)
        if (iphone) block("$name-iphone", 402, 874)
    }

    @Test fun settings() {
        if (out == null) return
        val (vm, close) = runBlocking { HomeNativeSessionRoutingTest().navigationFixture() }
        try {
            for (page in SettingsPage.entries) {
                sizes("settings-${page.route}") { name, w, h ->
                    shot(name, w, h, vm = vm) { SettingsScreen(onBack = {}, section = page.route, viewModel = vm) }
                }
            }
        } finally {
            runBlocking { close() }
        }
        report()
    }

    @Test fun firstRunHome() {
        if (out == null) return
        val (vm, close) = runBlocking { HomeNativeSessionRoutingTest().navigationFixture() }
        try {
            sizes("home-first-run") { name, w, h ->
                shot(name, w, h, vm = vm) { com.lumina.ui.screens.HomeScreen(viewModel = vm) }
            }
        } finally {
            runBlocking { close() }
        }
        report()
    }

    /** Home with computers on it, in dark and light Omarchy palettes. */
    @Test fun homeWithComputers() {
        if (out == null) return
        val computers = listOf(
            com.lumina.domain.model.RemoteHost("omarchy-id", "omarchy", Platform.LINUX, online = true, address = "192.168.1.20"),
            com.lumina.domain.model.RemoteHost("studio-id", "Studio", Platform.MACOS, online = false, address = "studio.local"),
            com.lumina.domain.model.RemoteHost("den-id", "den-pc", Platform.WINDOWS, online = true, address = "192.168.1.31"),
        )
        val (vm, close) = runBlocking { HomeNativeSessionRoutingTest().navigationFixture(computers) }
        try {
            runBlocking { withTimeout(5_000) { vm.container.stateFlow.first { (it.hosts + it.savedHosts).size >= 3 } } }
            for (theme in listOf("tokyo-night", "flexoki-light", "gruvbox")) {
                sizes("home-computers-$theme") { name, w, h ->
                    shot(name, w, h, theme = theme, vm = vm) { com.lumina.ui.screens.HomeScreen(viewModel = vm) }
                }
            }
        } finally {
            runBlocking { close() }
        }
        report()
    }

    /** Saved computers, empty and listed, with Add where each platform puts it. */
    @Test fun savedComputers() {
        if (out == null) return
        val (vm, close) = runBlocking { HomeNativeSessionRoutingTest().navigationFixture() }
        try {
            savedComputerShots("empty", vm)
            listOf("omarchy" to Platform.LINUX, "studio" to Platform.MACOS, "den-pc" to Platform.WINDOWS).forEach { (id, platform) ->
                vm.addSavedHost(id, id.replaceFirstChar(Char::uppercase), platform, "", null)
            }
            runBlocking { withTimeout(5_000) { vm.container.stateFlow.first { it.addressBook.size == 3 } } }
            savedComputerShots("list", vm)
            // Add is Home's own flow; it rises over the list and returns to it once saved.
            shot("saved-computers-add-desktop", 1100, 760, vm = vm, actions = { clickTag("saved-computers-add") }) {
                com.lumina.ui.screens.AddressBookScreen(onBack = {}, viewModel = vm, addPlacement = SavedComputersAddPlacement.Header)
            }
            shot("saved-computers-add-android", 390, 844, vm = vm, actions = { clickTag("saved-computers-add") }) {
                com.lumina.ui.screens.AddressBookScreen(onBack = {}, viewModel = vm, addPlacement = SavedComputersAddPlacement.Floating)
            }
            shot("saved-computers-add-iphone", 402, 874, vm = vm, actions = { clickTag("saved-computers-add") }) {
                com.lumina.ui.screens.AddressBookScreen(onBack = {}, viewModel = vm, addPlacement = SavedComputersAddPlacement.TopBarIcon)
            }
            sizes("saved-computers-edit", iphone = true) { n, w, h ->
                shot(n, w, h) {
                    com.lumina.ui.screens.AddressBookEntryDialog("192.168.1.20", "omarchy", Platform.LINUX, "Desk in the studio", {
                    }, { _, _, _ -> })
                }
            }
        } finally {
            runBlocking { close() }
        }
        report()
    }

    private fun savedComputerShots(state: String, vm: HomeViewModel) {
        shot("saved-computers-$state-desktop", 1100, 760, vm = vm) {
            com.lumina.ui.screens.AddressBookScreen(onBack = {}, viewModel = vm, addPlacement = SavedComputersAddPlacement.Header)
        }
        shot("saved-computers-$state-android", 390, 844, vm = vm) {
            com.lumina.ui.screens.AddressBookScreen(onBack = {}, viewModel = vm, addPlacement = SavedComputersAddPlacement.Floating)
        }
        // The floating Add must read as the primary action in light palettes too.
        shot("saved-computers-$state-light-android", 390, 844, theme = "flexoki-light", vm = vm) {
            com.lumina.ui.screens.AddressBookScreen(onBack = {}, viewModel = vm, addPlacement = SavedComputersAddPlacement.Floating)
        }
        shot("saved-computers-$state-ios", 390, 844, vm = vm) {
            com.lumina.ui.screens.AddressBookScreen(onBack = {}, viewModel = vm, addPlacement = SavedComputersAddPlacement.TopBarIcon)
        }
        shot("saved-computers-$state-ios26", 390, 844, vm = vm) {
            CompositionLocalProvider(LocalNativeNavigation provides NativeNavigation(push = {}, pop = {})) {
                com.lumina.ui.screens.AddressBookScreen(onBack = {}, viewModel = vm)
            }
        }
    }

    @Composable
    private fun Setup(startWithNearby: Boolean = false, startWithAddress: Boolean = false, startWithServices: Boolean = false) {
        com.lumina.ui.components.home.OmarchySetupSheet(
            preview = null,
            error = null,
            busy = false,
            onPreview = {},
            onConfirm = {},
            onDismiss = {},
            onVnc = {},
            onRdp = {},
            onDiscover = {},
            onAddress = {},
            onCode = { _, _ -> },
            onSupportCode = {},
            relayEnabled = true,
            startWithNearby = startWithNearby,
            startWithServices = startWithServices,
            startWithAddress = startWithAddress,
        )
    }

    @Test fun addComputer() {
        if (out == null) return
        sizes("add", iphone = true) { n, w, h -> shot(n, w, h) { Setup() } }
        sizes("add-nearby", iphone = true) { n, w, h -> shot(n, w, h) { Setup(startWithNearby = true) } }
        sizes("add-address", iphone = true) { n, w, h -> shot(n, w, h) { Setup(startWithAddress = true) } }
        sizes("add-services", iphone = true) { n, w, h -> shot(n, w, h) { Setup(startWithServices = true) } }
        sizes("add-setup", iphone = true) { n, w, h -> shot(n, w, h, actions = { click(l10n(Res.string.add_setup)) }) { Setup() } }
        sizes("add-setup-terminal", iphone = true) { n, w, h ->
            shot(n, w, h, actions = {
                click(l10n(Res.string.add_setup))
                click(l10n(Res.string.add_setup_terminal))
            }) { Setup() }
        }
        sizes("vnc", iphone = true) { n, w, h ->
            shot(n, w, h) { com.lumina.ui.components.LuminaAddVncMachineSheet(visible = true, onDismiss = {}, onSave = {}) }
        }
        sizes("rename", iphone = true) { n, w, h ->
            shot(n, w, h) { com.lumina.ui.components.LuminaRenameHostDialog(true, "omarchy", {}, {}) }
        }
        for ((name, qr) in listOf("invite" to false, "invite-qr" to true)) {
            sizes(name, iphone = true) { n, w, h ->
                shot(n, w, h, actions = { if (qr) click(l10n(Res.string.common_qr_code)) }) {
                    com.lumina.ui.components.LuminaInvitationSheet(
                        visible = true,
                        url = "lumina://host?data=eyJ2ZXJzaW9uIjoxLCJuYW1lIjoib21hcmNoeSJ9",
                        webUrl = "https://lumina.app/connect#eyJ2ZXJzaW9uIjoxfQ",
                        isLoading = false,
                        onCopy = {},
                        onDismiss = {},
                        deviceId = "482913076",
                        password = "k7f-29x",
                    )
                }
            }
        }
        sizes("add-id", iphone = true) { n, w, h -> shot(n, w, h, actions = { type("482 913 076") }) { Setup(startWithAddress = true) } }
        sizes("share-onboarding", iphone = true) { n, w, h ->
            shot(n, w, h) {
                com.lumina.ui.platform.HostOnboardingSheet(visible = true, onDismiss = {}, onStartSharing = { Result.success(Unit) })
            }
        }
        report()
    }

    @Test fun session() {
        if (out == null) return
        for ((label, status, error) in listOf(
            Triple("connecting", ConnectionStatus.CONNECTING, null),
            Triple("failed", ConnectionStatus.ERROR, "The other computer didn’t answer. Make sure Lumina is sharing there and try again."),
        )) {
            sizes("session-$label", iphone = true) { n, w, h ->
                shot(n, w, h) {
                    com.lumina.ui.components.session.SessionConnectDialog(
                        title = "Omarchy",
                        pathLabel = "On this network",
                        status = status,
                        errorMessage = error,
                        onCancel = {},
                        onRetry = {},
                    )
                }
            }
        }
        for ((label, access) in listOf(
            "ask" to null,
            "ask-waiting" to com.lumina.ui.viewmodel.AccessAskUi(verbatim("Omarchy"), code = "482 913"),
            "ask-declined" to
                com.lumina.ui.viewmodel.AccessAskUi(verbatim("Omarchy"), code = "482 913", error = verbatim("Declined on Omarchy.")),
        )) {
            sizes("session-$label", iphone = true) { n, w, h ->
                shot(n, w, h) {
                    com.lumina.ui.components.session.SessionConnectDialog(
                        title = "Omarchy",
                        pathLabel = "On this network",
                        status = ConnectionStatus.ERROR,
                        errorMessage = com.lumina.ui.viewmodel.NOT_PAIRED_MESSAGE,
                        onCancel = {},
                        onRetry = {},
                        access = access,
                        onAsk = {},
                    )
                }
            }
        }
        sizes("session-stage") { n, w, h ->
            shot(n, w, h) {
                com.lumina.ui.components.session.SessionConnectionStage(
                    ConnectionStatus.CONNECTING,
                    false,
                    {},
                    Modifier.fillMaxSize(),
                    title = "Omarchy",
                    pathLabel = "On this network",
                )
            }
        }
        sizes("session-chat", iphone = true) { n, w, h ->
            shot(n, w, h) {
                com.lumina.ui.components.session.SessionChatSheet(
                    true,
                    listOf(
                        com.lumina.engine.protocol.ChatMessage("Can you see the build log?", fromHost = true, timestampMs = 0),
                        com.lumina.engine.protocol.ChatMessage("Yep, opening it now", fromHost = false, timestampMs = 0),
                    ),
                    { true },
                    {},
                )
            }
        }
        sizes("session-transfer", iphone = true) { n, w, h ->
            shot(n, w, h) { com.lumina.ui.components.session.SessionTransferDialog({}, { _, _ -> }) }
        }
        // An error lives in the sheet whose step failed: here, a folder that wouldn't open.
        sizes("error-in-sheet", iphone = true) { n, w, h ->
            shot(n, w, h) {
                com.lumina.ui.components.LuminaRemoteFinderSheet(
                    visible = true,
                    loading = false,
                    listing = com.lumina.engine.protocol.RemoteDirectoryListing(
                        currentPath = "/home/omarchy/Projects",
                        parentPath = "/home/omarchy",
                        error = "Permission denied",
                    ),
                    onDismiss = {},
                    onRefresh = {},
                    onNavigateUp = {},
                    onOpenPath = {},
                    onDownloadFile = {},
                    onUploadHere = {},
                )
            }
        }
        sizes("session-stage-reconnecting") { n, w, h ->
            shot(n, w, h) {
                com.lumina.ui.components.session.SessionConnectionStage(
                    ConnectionStatus.RECONNECTING,
                    false,
                    {},
                    Modifier.fillMaxSize(),
                    title = "Omarchy",
                    pathLabel = "On this network",
                )
            }
        }
        sizes("session-deck") { n, w, h ->
            shot(n, w, h) { com.lumina.ui.components.session.SessionControlDeckPreview() }
        }
        report()
    }

    private fun ImageComposeScene.clickTag(tag: String) {
        val node = nodes().first { it.config.getOrNull(SemanticsProperties.TestTag) == tag }
        node.config[SemanticsActions.OnClick].action!!.invoke()
        settle()
    }

    /** A stand-in remote Hyprland desktop: Waybar, a tall window and two stacked ones. */
    @Composable
    private fun StandInDesktop(modifier: Modifier = Modifier) {
        androidx.compose.foundation.Canvas(modifier.fillMaxSize()) {
            drawRect(androidx.compose.ui.graphics.Color(0xFF1A1B26))
            drawRect(
                androidx.compose.ui.graphics.Color(0xFF16161E),
                size = androidx.compose.ui.geometry.Size(
                    size.width,
                    size.height * 0.035f,
                ),
            )
            val gap = size.width * 0.012f
            val top = size.height * 0.035f + gap
            val tall = androidx.compose.ui.geometry.Size(size.width * 0.58f - gap * 1.5f, size.height - top - gap)
            drawRect(androidx.compose.ui.graphics.Color(0xFF24283B), androidx.compose.ui.geometry.Offset(gap, top), tall)
            val rightX = gap * 2 + tall.width
            val rightW = size.width - rightX - gap
            val half = (tall.height - gap) / 2
            drawRect(
                androidx.compose.ui.graphics.Color(0xFF2F3549),
                androidx.compose.ui.geometry.Offset(rightX, top),
                androidx.compose.ui.geometry.Size(rightW, half),
            )
            drawRect(
                androidx.compose.ui.graphics.Color(0xFF24283B),
                androidx.compose.ui.geometry.Offset(rightX, top + half + gap),
                androidx.compose.ui.geometry.Size(rightW, half),
            )
            drawRect(
                androidx.compose.ui.graphics.Color(0xFF7AA2F7),
                androidx.compose.ui.geometry.Offset(gap, top),
                androidx.compose.ui.geometry.Size(tall.width, 2f),
            )
        }
    }

    @Composable
    private fun LiveDeck(
        live: Boolean = true,
        enabled: Boolean = true,
        connected: Boolean = true,
        error: String? = null,
        watchOnly: Boolean = false,
        stalled: Boolean = false,
        graphs: Boolean = false,
    ) {
        val video = com.lumina.ui.components.session.NativeDeckVideo(
            enabled = enabled,
            changing = false,
            live = live,
            connected = connected,
            error = error,
            width = 2560,
            height = 1440,
            touchMode = false,
            audioSupported = true,
            audioEnabled = true,
            onEnabledChange = {},
            onTouchModeChange = {},
            onFit = {},
            onToggleAudio = {},
            surface = { StandInDesktop() },
        )
        val samples = (0 until 50).map { i ->
            com.lumina.ui.components.session.SessionPerformanceSample(
                timeMs = i * 500L,
                fps = 58.0 + (i % 5),
                presented = true,
                roundTripMs = 9.0 + (i % 7),
                frameAgeMs = 22.0 + (i % 9),
            )
        }
        com.lumina.ui.components.session.SessionControlDeckPreview(
            nativeVideo = video,
            watchOnly = watchOnly,
            videoStalled = stalled,
            performanceOverlay = if (graphs) {
                { modifier -> com.lumina.ui.components.session.SessionPerformanceGraphs(samples, true, true, {}, modifier) }
            } else {
                null
            },
        )
    }

    /** Sizes for the session: desktop, phone portrait and phone landscape (touch). */
    private fun sessionSizes(name: String, block: (String, Int, Int, Boolean) -> Unit) {
        block("$name-desktop", 1100, 760, false)
        block("$name-phone", 390, 844, true)
        block("$name-landscape", 844, 390, true)
    }

    /** The live session deck: what people look at for hours. Dark and light, every size. */
    @Test fun sessionDeck() {
        if (out == null) return
        for (theme in listOf("tokyo-night", "flexoki-light")) {
            val t = if (theme == "tokyo-night") "dark" else "light"
            sessionSizes("deck-live-$t") { n, w, h, touch -> shot(n, w, h, theme = theme, touch = touch) { LiveDeck() } }
            sessionSizes("deck-windows-$t") { n, w, h, touch ->
                shot(n, w, h, theme = theme, touch = touch, actions = { clickTag("session-windows") }) { LiveDeck() }
            }
            sessionSizes("deck-more-$t") { n, w, h, touch ->
                shot(n, w, h, theme = theme, touch = touch, actions = { clickTag("session-more") }) { LiveDeck() }
            }
            sessionSizes("deck-graphs-$t") { n, w, h, touch -> shot(n, w, h, theme = theme, touch = touch) { LiveDeck(graphs = true) } }
        }
        // The phone's typing strip and trackpad, opened from the thumb keys.
        for ((name, label) in listOf("deck-typing" to Res.string.session_keyboard, "deck-trackpad" to Res.string.session_trackpad)) {
            shot("$name-phone", 390, 844, touch = true, actions = { click(l10n(label)) }) { LiveDeck() }
            shot("$name-landscape", 844, 390, touch = true, actions = { click(l10n(label)) }) { LiveDeck() }
        }
        sessionSizes("deck-starting") { n, w, h, touch -> shot(n, w, h, touch = touch) { LiveDeck(live = false) } }
        sessionSizes("deck-video-off") { n, w, h, touch -> shot(n, w, h, touch = touch) { LiveDeck(enabled = false) } }
        sessionSizes("deck-view-only") { n, w, h, touch -> shot(n, w, h, touch = touch) { LiveDeck(watchOnly = true) } }
        sessionSizes("deck-stalled") { n, w, h, touch -> shot(n, w, h, touch = touch) { LiveDeck(stalled = true) } }
        sessionSizes("deck-lost") { n, w, h, touch ->
            shot(n, w, h, touch = touch) { LiveDeck(connected = false, live = false) }
        }
        sessionSizes("session-error") { n, w, h, touch ->
            shot(n, w, h, touch = touch) {
                Box(Modifier.fillMaxSize()) {
                    StandInDesktop(Modifier.fillMaxSize())
                    com.lumina.ui.components.session.SessionErrorOverlay(
                        message = "The connection to Omarchy was lost.",
                        onRetry = {},
                        onLeave = {},
                        modifier = Modifier.align(androidx.compose.ui.Alignment.Center),
                    )
                }
            }
        }
        sessionSizes("session-keyboard") { n, w, h, touch ->
            shot(n, w, h, touch = touch) {
                Box(Modifier.fillMaxSize()) {
                    StandInDesktop(Modifier.fillMaxSize())
                    com.lumina.ui.components.LuminaRemoteKeyboardSheet(visible = true, onDismiss = {
                    }, onSendText = { _, _ -> }, onReadClipboard = { null })
                }
            }
        }
        report()
    }

    private fun report() {
        if (failures.isNotEmpty()) {
            File(out, "failures.txt").appendText(failures.joinToString("\n", postfix = "\n"))
            failures.clear()
        }
    }
}
