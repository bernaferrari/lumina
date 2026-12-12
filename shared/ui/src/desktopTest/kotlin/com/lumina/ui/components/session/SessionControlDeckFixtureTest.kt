package com.lumina.ui.components.session

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionMenuItem
import com.lumina.engine.protocol.DesktopCompanionNotification
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.sunshine.SunshineStreamState
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_desktop_accepted_action
import com.lumina.ui.res.msg_sending_2
import com.lumina.ui.res.session_close_menu
import com.lumina.ui.res.session_omarchy_menu
import com.lumina.ui.res.session_session_tools
import com.lumina.ui.res.session_workspaces
import com.lumina.ui.res.ui_pair_sunshine_4ee945
import com.lumina.ui.res.ui_refresh_controls_24873c
import com.lumina.ui.res.ui_retry_connection_eccee4
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.viewmodel.withNotificationContentConsent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
/**
 * Fixture matrix for the deck's inert controls (N08): a Sunshine-only session
 * mounts the deck with a placeholder snapshot (supported = false), which must
 * never grow a workspace chip or a notification bell; a companion session shows
 * both. Also pins the N11 picker-state keying: a rename keeps the search.
 */
@OptIn(ExperimentalComposeUiApi::class)
class SessionControlDeckFixtureTest {
    @Test fun controlsFailureRetriesOnlyControlsWithOrWithoutAPreviousSnapshot() {
        for (snapshot in listOf(null, companionSnapshot)) {
            var refreshes = 0
            var reconnects = 0
            val scene = ImageComposeScene(480, 800, Density(1f)) {
                LuminaTheme {
                    SessionControlDeck(
                        visible = true, snapshot = snapshot, loading = false, errorMessage = "Desktop controls unavailable",
                        watchOnly = false, onRefresh = { refreshes++ }, onReconnect = { reconnects++ },
                        onDismiss = {}, onDisconnect = {}, onInvokeAction = {},
                    )
                }
            }
            try {
                scene.draw()
                val before = refreshes
                scene.nodes().single { node ->
                    node.config.getOrNull(SemanticsProperties.Text)?.any {
                        it.text == l10n(Res.string.ui_refresh_controls_24873c)
                    } == true &&
                        node.config.getOrNull(SemanticsActions.OnClick) != null
                }.config[SemanticsActions.OnClick].action!!.invoke()
                assertEquals(before + 1, refreshes)
                assertEquals(0, reconnects)
            } finally {
                scene.close()
            }
        }
    }

    @Test fun menuActionsShowProgressAndOutcomeWithoutMovingRowsOrRepeatingTheAction() {
        for ((width, height) in listOf(1200 to 800, 640 to 312)) {
            val launch = DesktopCompanionAction("menu_action", "launch.editor")
            val menuSnapshot = companionSnapshot.copy(
                menu = listOf(
                    DesktopCompanionMenuItem("apps", label = "Apps"),
                    DesktopCompanionMenuItem("editor", "apps", "Editor", action = launch),
                ),
            )
            var status by mutableStateOf<String?>(null)
            var dismissMenu by mutableStateOf(false)
            var pictureBounds: Rect? = null
            var pictureMounted = false
            var pictureMounts = 0
            val actions = mutableListOf<DesktopCompanionAction>()
            val scene = ImageComposeScene(width, height, Density(1f)) {
                LuminaTheme {
                    SessionControlDeck(
                        visible = true, snapshot = menuSnapshot, loading = false, errorMessage = null,
                        watchOnly = false, onRefresh = {}, onDismiss = {}, onDisconnect = {},
                        onInvokeAction = {
                            actions += it
                            status = "Sending…"
                        },
                        actionStatus = status.takeUnless { dismissMenu },
                        actionDismissesMenu = dismissMenu,
                        fullScreen = true,
                        sessionInputAvailable = true,
                        nativeVideo = NativeDeckVideo(
                            enabled = false, changing = false, live = true, connected = true, error = null,
                            width = 1280, height = 720, touchMode = false, audioSupported = false, audioEnabled = false,
                            onEnabledChange = {}, onTouchModeChange = {}, onFit = {}, onToggleAudio = {},
                            surface = {
                                DisposableEffect(Unit) {
                                    pictureMounted = true
                                    pictureMounts++
                                    onDispose { pictureMounted = false }
                                }
                                Box(Modifier.fillMaxSize().onGloballyPositioned { pictureBounds = it.boundsInRoot() })
                            },
                        ),
                    )
                }
            }
            var frameTime = System.nanoTime()
            fun settle() {
                repeat(40) {
                    Snapshot.sendApplyNotifications()
                    frameTime += 16_666_667L
                    scene.render(frameTime)
                }
            }
            fun invoke(label: String) {
                scene.nodes().single {
                    (
                        it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true ||
                            (
                                label == "Tools" &&
                                    l10n(Res.string.session_omarchy_menu) in
                                    it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                                )
                        ) &&
                        it.config.getOrNull(SemanticsActions.OnClick) != null
                }.config[SemanticsActions.OnClick].action!!.invoke()
                settle()
            }
            fun editorRow() = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Run Editor") == true
            }
            fun dockButton() = assertNotNull(
                scene.nodes().singleOrNull {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.session_omarchy_menu)) == true &&
                        it.config.getOrNull(SemanticsActions.OnClick) != null
                },
                "The Tools dock action must be measurable before and after the modal",
            )
            fun geometry() = listOf(
                editorRow().boundsInRoot,
                assertNotNull(
                    scene.nodes().singleOrNull {
                        it.config.getOrNull(SemanticsProperties.PaneTitle) == l10n(Res.string.session_session_tools)
                    },
                    "The active tools panel must expose its measured pane bounds",
                ).boundsInRoot,
                assertNotNull(pictureBounds, "The fixture must measure the mounted native picture through actual layout"),
            )
            try {
                settle()
                val originalDock = dockButton().boundsInRoot
                val originalPicture = assertNotNull(pictureBounds)
                invoke("Tools")
                invoke("Apps")
                val before = geometry()
                assertTrue(
                    before.all {
                        it.width > 0f && it.height > 0f
                    },
                    "The fixture must measure mounted picture and panel bounds",
                )
                assertTrue(before.first().height >= 48f, "A menu action retains its complete hit target")
                invoke("Editor")
                assertEquals(listOf(launch), actions)
                assertTrue(l10n(Res.string.msg_sending_2) in scene.texts(), "The active dialog must expose the actual action progress")
                assertEquals(before, geometry(), "Pending feedback must not move the menu, panel or picture")
                status = l10n(Res.string.msg_desktop_accepted_action)
                settle()
                assertTrue(
                    l10n(Res.string.msg_desktop_accepted_action) in scene.texts(),
                    "The action result must stay visible while the dialog is open",
                )
                assertEquals(before, geometry())
                status = "Action failed"
                settle()
                assertTrue("Action failed" in scene.texts())
                assertEquals(before, geometry())
                assertEquals(listOf(launch), actions, "Feedback updates must not invoke or retry the remote action")
                assertTrue(pictureMounted, "The modal keeps the native picture mounted throughout feedback")
                assertEquals(1, pictureMounts, "Opening tools and action feedback must not remount the native presenter")
                // An accepted app launch closes the modal. A stale success must
                // not close it again when the person opens the menu later.
                status = "Open request sent for Editor."
                dismissMenu = true
                settle()
                assertFalse(
                    scene.nodes().any {
                        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.session_close_menu)) == true
                    },
                )
                assertFalse("Open request sent for Editor." in scene.texts())
                invoke("Tools")
                assertTrue(
                    scene.nodes().any {
                        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.session_close_menu)) == true
                    },
                )
                scene.nodes().single {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.session_close_menu)) == true
                }.config[SemanticsActions.OnClick].action!!.invoke()
                settle()
                assertEquals(originalDock, dockButton().boundsInRoot, "Closing the modal restores the dock at its original anchor")
                assertEquals(originalPicture, pictureBounds)
            } finally {
                scene.close()
            }
        }
    }

    @Test fun nativeVideoUsesSharedMenusWithoutSunshinePairingOnPhoneAndDesktop() {
        for ((width, height) in listOf(390 to 844, 1200 to 800)) {
            var probes = 0
            var enabledRequests = 0
            val scene = ImageComposeScene(width, height, Density(1f)) {
                LuminaTheme(darkTheme = true) {
                    SessionControlDeck(
                        visible = true, snapshot = companionSnapshot, loading = false, errorMessage = null,
                        watchOnly = false, onRefresh = {}, onDismiss = {}, onDisconnect = {}, onInvokeAction = {},
                        fullScreen = true, sessionInputAvailable = true,
                        onProbeSunshine = { probes++ },
                        nativeVideo = NativeDeckVideo(
                            enabled = false, changing = false, live = true, connected = true, error = null,
                            width = 1280, height = 720, touchMode = false, audioSupported = true, audioEnabled = true,
                            onEnabledChange = { if (it) enabledRequests++ }, onTouchModeChange = {}, onFit = {}, onToggleAudio = {},
                            surface = { androidx.compose.material3.Text("Native picture") },
                        ),
                    )
                }
            }
            try {
                scene.draw()
                assertTrue(probes == 0, "Native sessions never probe Sunshine")
                assertTrue("Native picture" in scene.texts(), "Pause retains the native presenter")
                assertFalse(
                    scene.texts().any {
                        it.contains(l10n(Res.string.ui_pair_sunshine_4ee945))
                    },
                    "Native credentials need no Sunshine pairing",
                )
                scene.nodes().single { node ->
                    node.config.getOrNull(SemanticsProperties.TestTag) == "session-more"
                }.config[SemanticsActions.OnClick].action!!.invoke()
                scene.draw()
                assertTrue(
                    scene.descriptions().any { it.startsWith("Notifications") } ||
                        scene.texts().any { it.startsWith("Notifications") },
                    "Notifications stay accessible from the header or its menu",
                )
                scene.nodes().single { node ->
                    node.config.getOrNull(SemanticsProperties.TestTag) == "session-view" &&
                        node.config.getOrNull(SemanticsActions.OnClick) != null
                }.config[SemanticsActions.OnClick].action!!.invoke()
                scene.draw()
                scene.nodes().single { node ->
                    node.config.getOrNull(SemanticsProperties.TestTag) == "session-video-toggle" &&
                        node.config.getOrNull(SemanticsActions.OnClick) != null
                }.config[SemanticsActions.OnClick].action!!.invoke()
                assertTrue(enabledRequests == 1, "Pause resumes through the native media owner")
                assertTrue(probes == 0)
            } finally {
                scene.close()
            }
        }
    }

    @Test fun nativePictureAppearsBeforeCompanionMetadataArrives() {
        val scene = ImageComposeScene(1200, 800, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                SessionControlDeck(
                    visible = true, snapshot = null, loading = true, errorMessage = null,
                    watchOnly = false, onRefresh = {}, onDismiss = {}, onDisconnect = {}, onInvokeAction = {},
                    fullScreen = true, sessionInputAvailable = true,
                    nativeVideo = NativeDeckVideo(
                        enabled = true, changing = false, live = true, connected = true, error = null,
                        width = 1280, height = 720, touchMode = false, audioSupported = false, audioEnabled = false,
                        onEnabledChange = {}, onTouchModeChange = {}, onFit = {}, onToggleAudio = {},
                        surface = { androidx.compose.material3.Text("Native picture before metadata") },
                    ),
                )
            }
        }
        try {
            scene.draw()
            assertTrue("Native picture before metadata" in scene.texts())
            assertFalse(scene.texts().any { it.contains(l10n(Res.string.ui_pair_sunshine_4ee945)) })
        } finally {
            scene.close()
        }
    }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun ImageComposeScene.texts() = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }
    private fun ImageComposeScene.descriptions() = nodes().flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
    private fun ImageComposeScene.draw() {
        Snapshot.sendApplyNotifications()
        render(System.nanoTime())
    }

    private val companionSnapshot = fineControlFixture().copy(
        notifications = listOf(DesktopCompanionNotification(1, "Ghostty", "Build finished", "Tests passed in 4s")),
    )

    private val sunshineOnlySnapshot = DesktopCompanionSnapshot(schema = 1, supported = false, videoEnabled = true)

    @Test fun sunshineOnlyRetryStartsTheStreamAfterAnUnreachableProbe() {
        var streamStarts = 0
        var probes = 0
        val scene = ImageComposeScene(390, 844, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                SessionControlDeck(
                    visible = true,
                    snapshot = sunshineOnlySnapshot,
                    loading = false,
                    errorMessage = null,
                    watchOnly = false,
                    onRefresh = {},
                    onDismiss = {},
                    onDisconnect = {},
                    onInvokeAction = {},
                    fullScreen = true,
                    videoOnly = true,
                    sunshineVideoEnabled = true,
                    sunshineState = SunshineStreamState(),
                    sunshineIdentityAvailable = false,
                    sunshineError = "Sunshine request timed out",
                    onProbeSunshine = { probes++ },
                    onStartSunshine = { streamStarts++ },
                )
            }
        }
        try {
            scene.draw()
            val initialProbes = probes
            assertTrue(initialProbes == 1, "Sunshine-only startup probes once to surface reachability errors")
            scene.nodes().single { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == l10n(Res.string.ui_retry_connection_eccee4) } == true &&
                    node.config.getOrNull(SemanticsActions.OnClick) != null
            }.config[SemanticsActions.OnClick].action!!.invoke()
            assertTrue(streamStarts == 1, "Retry must attempt the Sunshine stream, including its live probe")
            assertTrue(probes == initialProbes, "Retry must not stop after a probe without starting video")
        } finally {
            scene.close()
        }
    }

    @Test fun sunshineOnlyShowsNoWorkspaceChipAndNoBell() {
        val scene = ImageComposeScene(390, 844, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                SessionControlDeck(
                    visible = true,
                    snapshot = sunshineOnlySnapshot,
                    loading = false,
                    errorMessage = null,
                    watchOnly = false,
                    onRefresh = {},
                    onDismiss = {},
                    onDisconnect = {},
                    onInvokeAction = {},
                    fullScreen = true,
                    hostName = "Studio",
                    videoOnly = true,
                    sunshineVideoEnabled = true,
                )
            }
        }
        try {
            scene.draw()
            val texts = scene.texts()
            assertFalse("Code" in texts, "No workspace chip on a Sunshine-only placeholder")
            assertFalse(l10n(Res.string.session_workspaces) in texts, "No workspace affordance at all without the companion API")
            assertFalse(scene.descriptions().any { it.startsWith("Notifications") }, "No notification bell on a Sunshine-only placeholder")
        } finally {
            scene.close()
        }
    }

    @Test fun companionSessionShowsBothTheChipAndTheBell() {
        val scene = ImageComposeScene(390, 844, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                SessionControlDeck(
                    visible = true,
                    snapshot = companionSnapshot,
                    loading = false,
                    errorMessage = null,
                    watchOnly = false,
                    onRefresh = {},
                    onDismiss = {},
                    onDisconnect = {},
                    onInvokeAction = {},
                    fullScreen = true,
                    hostName = "Studio",
                    sunshineVideoEnabled = true,
                )
            }
        }
        try {
            scene.draw()
            assertTrue("Code" in scene.texts(), "The narrow header’s workspace chip names the active workspace")
            assertTrue(scene.descriptions().any { it.startsWith("Notifications") }, "The bell renders for a companion host")
        } finally {
            scene.close()
        }
    }

    @Test fun renamingTheComputerKeepsThePickersSearch() {
        var hostName by mutableStateOf("Studio")
        val scene = ImageComposeScene(390, 844, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                SessionControlDeck(
                    visible = true,
                    snapshot = fineControlFixture(),
                    loading = false,
                    errorMessage = null,
                    watchOnly = false,
                    onRefresh = {},
                    onDismiss = {},
                    onDisconnect = {},
                    onInvokeAction = {},
                    fullScreen = true,
                    hostName = hostName,
                    hostId = "studio-1",
                    sunshineVideoEnabled = true,
                )
            }
        }
        try {
            scene.draw()
            // Open the overview through the header chip, the way a person does.
            scene.nodes().single { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Code" } == true &&
                    node.config.getOrNull(SemanticsActions.OnClick) != null
            }.config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()
            scene.nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
                .config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("Host logs"))
            scene.draw()
            // The remote's window strip behind the overview also lists titles, so
            // assert on the picker's own rows ("Open …" descriptions).
            assertTrue(scene.descriptions().any { it.startsWith("Open Host logs") }, "The search field holds the query")
            assertFalse(scene.descriptions().any { it.startsWith("Open camera.rs") }, "The query filters the picker rows")

            // A rename is a display change only: same computer id, same generation —
            // the picker state (search included) must survive it (N11).
            hostName = "Atelier"
            scene.draw()
            assertTrue("Atelier" in scene.texts(), "The renamed computer is displayed")
            assertTrue(scene.descriptions().any { it.startsWith("Open Host logs") }, "The search survives the rename")
            assertFalse(scene.descriptions().any { it.startsWith("Open camera.rs") }, "The filtered view survives the rename")
        } finally {
            scene.close()
        }
    }

    @Test fun aStrippedSnapshotNeverRendersBodiesEvenWithBannersOn() {
        val scene = ImageComposeScene(390, 844, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                SessionControlDeck(
                    visible = true,
                    snapshot = companionSnapshot.withNotificationContentConsent(false),
                    loading = false,
                    errorMessage = null,
                    watchOnly = false,
                    onRefresh = {},
                    onDismiss = {},
                    onDisconnect = {},
                    onInvokeAction = {},
                    fullScreen = true,
                    hostName = "Studio",
                    sunshineVideoEnabled = true,
                    notificationBanners = true,
                )
            }
        }
        try {
            scene.draw()
            // Open the inbox: the quiet indicator alone never lists anything.
            scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.any { description ->
                    description.startsWith("Notifications")
                } ==
                    true &&
                    it.config.getOrNull(SemanticsActions.OnClick) != null
            }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()
            val texts = scene.texts()
            assertFalse("Tests passed in 4s" in texts, "A body must never render without consent")
            assertFalse("Build finished" in texts, "A summary must never render without consent")
            assertTrue("Ghostty" in texts, "The app name stays")
        } finally {
            scene.close()
        }
    }
}
