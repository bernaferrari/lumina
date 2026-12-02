package com.lumina.ui.components.session

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.lumina.engine.protocol.*
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.ui.res.Res
import com.lumina.ui.res.desktop_floating
import com.lumina.ui.res.desktop_scrolling
import com.lumina.ui.res.desktop_tiling
import com.lumina.ui.res.desktop_workspace_layout
import com.lumina.ui.res.companion_close_keyboard
import com.lumina.ui.res.settings_selected
import com.lumina.ui.res.fine_controls_unavailable
import com.lumina.ui.res.common_keyboard
import com.lumina.ui.res.fine_windows
import com.lumina.ui.res.on_screen_keyboard
import com.lumina.ui.res.session_arrow_down
import com.lumina.ui.res.session_arrow_left
import com.lumina.ui.res.session_arrow_right
import com.lumina.ui.res.session_arrow_up
import com.lumina.ui.res.session_choose_a_window
import com.lumina.ui.res.session_close_menu
import com.lumina.ui.res.session_reconnect
import com.lumina.ui.res.session_enter
import com.lumina.ui.res.session_escape
import com.lumina.ui.res.session_exit_full_screen
import com.lumina.ui.res.session_full_screen
import com.lumina.ui.res.session_hide
import com.lumina.ui.res.companion_video_not_streaming
import com.lumina.ui.res.session_trackpad
import com.lumina.ui.res.sui_pointer_tap_to_click
import com.lumina.ui.res.desktop_workspace_maps
import com.lumina.ui.res.session_open
import com.lumina.ui.res.session_options_for
import com.lumina.ui.res.session_session_tools
import com.lumina.ui.res.session_show_window_controls
import com.lumina.ui.res.session_tile
import com.lumina.ui.res.sui_key_alt
import com.lumina.ui.res.sui_key_ctrl
import com.lumina.ui.res.sui_key_super
import com.lumina.ui.res.ui_capture_share_3da814
import com.lumina.ui.res.ui_copy_screenshot_b4de2a
import com.lumina.ui.res.common_disconnect
import com.lumina.ui.res.ui_fit_desktop_264c45
import com.lumina.ui.res.ui_menu_57f5f5
import com.lumina.ui.res.ui_pinned_f93121
import com.lumina.ui.res.sui_pointer_mode
import com.lumina.ui.res.ui_refresh_controls_24873c
import com.lumina.ui.res.ui_remote_desktop_video_3d41ec
import com.lumina.ui.res.ui_save_screenshot_e56ce5
import com.lumina.ui.res.settings_title
import com.lumina.ui.res.ui_view_69bd4e
import com.lumina.ui.res.common_more
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import java.io.File
import kotlin.test.*

internal fun fineControlFixture() = DesktopCompanionSnapshot(
    1,
    true,
    videoEnabled = false,
    generation = 1,
    revision = 1,
    workspaces = listOf(DesktopCompanionWorkspace(1, "Code", true, 3), DesktopCompanionWorkspace(2, "Logs", false, 1)),
    capabilities = listOf("move_window_to_workspace", "window_state", "remote_navigation"),
    menu = listOf(DesktopCompanionMenuItem("apps", label = "Apps")),
    windows = listOf(
        DesktopCompanionWindow("a", "camera.rs", "Neovim", 1, true),
        DesktopCompanionWindow("b", "Project terminal", "Ghostty", 1, false),
        DesktopCompanionWindow("c", "Today", "Notes", 1, false),
        DesktopCompanionWindow("d", "Host logs", "Ghostty", 2, false),
    ),
)

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class FineControlLayoutTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun SemanticsNode.text(value: String) = config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true ||
        (
            value in setOf(l10n(Res.string.fine_windows), "Tools", l10n(Res.string.common_keyboard)) &&
                descendants(this).any { it.named(if (value == "Tools") "Omarchy menu" else value) }
            )
    private fun SemanticsNode.named(value: String) = config.getOrNull(SemanticsProperties.ContentDescription)?.contains(value) == true
    private fun ImageComposeScene.draw(name: String) {
        Snapshot.sendApplyNotifications()
        val image = render(System.nanoTime())
        File("build/outputs/fine-control/$name.png").apply {
            parentFile.mkdirs()
            writeBytes(image.encodeToData()!!.bytes)
        }
    }

    @Test fun windowsCanSetEachLayoutOnTheActiveWorkspace() {
        var snapshot by mutableStateOf(fineControlFixture())
        val actions = mutableListOf<DesktopCompanionAction>()
        val scene = ImageComposeScene(390, 844, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                CompanionWindowPicker(snapshot, true, actions::add, {})
            }
        }
        try {
            val label = l10n(Res.string.desktop_workspace_layout, 1)
            scene.draw("windows-without-layout-support")
            assertFalse(scene.nodes().any { it.named(label) })
            snapshot = snapshot.copy(capabilities = snapshot.capabilities + "workspace_layout")
            scene.draw("windows-with-layout-control")
            val modes = listOf(
                "floating" to Res.string.desktop_floating,
                "scrolling" to Res.string.desktop_scrolling,
                "dwindle" to Res.string.desktop_tiling,
            )
            for ((mode, name) in modes) {
                val modeName = l10n(name)
                scene.nodes().single { it.named(label) }.config[SemanticsActions.OnClick].action!!.invoke()
                scene.draw("workspace-layout-menu")
                val option = scene.nodes().single { node ->
                    node.config.getOrNull(SemanticsProperties.Selected) == false && descendants(node).any { it.text(modeName) }
                }
                option.config[SemanticsActions.OnClick].action!!.invoke()
                scene.draw("layout-awaiting-host")
                assertEquals(DesktopCompanionAction("workspace_layout", "1@$mode").scopedTo(snapshot), actions.single())
                actions.clear()
                snapshot = snapshot.copy(workspaces = snapshot.workspaces.map { if (it.active) it.copy(layout = mode) else it })
                scene.draw("layout-confirmed")
                assertEquals(modeName, scene.nodes().single { it.named(label) }.config[SemanticsProperties.StateDescription])
            }
        } finally {
            scene.close()
        }
    }

    @Test fun pickerSearchAndOverflowDoNotFocusAndSelectionWaitsForHost() {
        var snapshot by mutableStateOf(fineControlFixture())
        val actions = mutableListOf<DesktopCompanionAction>()
        var confirmed = 0
        val scene = ImageComposeScene(390, 844, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                CompanionWindowPicker(snapshot, true, actions::add, {}, onFocused = { confirmed++ })
            }
        }
        try {
            scene.draw("picker-phone")
            scene.nodes().single {
                it.named(l10n(Res.string.session_options_for, "Project terminal"))
            }.config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("picker-options")
            assertTrue(actions.isEmpty(), "Options must not focus the window")
            // Dismiss the popup through its semantics before searching.
            scene.nodes().firstOrNull { it.config.getOrNull(SemanticsActions.Dismiss) != null }
                ?.config?.get(SemanticsActions.Dismiss)?.action?.invoke()
            scene.draw("picker-closed-options")
            scene.nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
                .config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("Host logs"))
            scene.draw("picker-search")
            assertTrue(actions.isEmpty(), "Typing a local search must never emit host input")
            val row = scene.nodes().single { it.named(l10n(Res.string.session_open, "Host logs", "Ghostty")) }
            assertTrue(row.boundsInRoot.height >= 48f)
            val rowBefore = row.boundsInRoot
            row.config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("picker-pending")
            assertEquals(
                rowBefore,
                scene.nodes().single {
                    it.named(l10n(Res.string.session_open, "Host logs", "Ghostty"))
                }.boundsInRoot,
                "Pending focus must not shift the window under the pointer",
            )
            assertFalse(scene.nodes().any { it.text("Waiting for computer…") })
            assertEquals("d", actions.single().target)
            assertEquals(1L, actions.single().generation)
            assertEquals(0, confirmed)
            snapshot = snapshot.copy(revision = 2, windows = snapshot.windows.map { it.copy(focused = it.address == "d") })
            scene.draw("picker-confirmed")
            scene.draw("picker-after-confirmed")
            assertEquals(1, confirmed)
            assertEquals(1, actions.size, "Host observations must not echo another request")
        } finally {
            scene.close()
        }
    }

    @Test fun workspaceOverviewKeepsTouchTargetsAtCompactWideAndLargeTextSizes() {
        val overview = fineControlFixture().let { fixture ->
            fixture.copy(
                workspaces = fixture.workspaces.map { it.copy(windows = 2) },
                windows = fixture.windows.mapIndexed { index, window ->
                    window.copy(
                        workspaceId = if (index < 2) 1 else 2,
                        x = index % 2 * 960,
                        y = 0,
                        width = 960,
                        height = 1080,
                    )
                },
            )
        }
        val layouts = listOf(Triple(390, 1f, false), Triple(390, 1f, true), Triple(390, 2f, true), Triple(960, 1f, true))
        for ((width, scale, docked) in layouts) {
            val actions = mutableListOf<DesktopCompanionAction>()
            val scene = ImageComposeScene(width, 844, Density(1f, scale)) {
                LuminaTheme(darkTheme = true) {
                    MaterialTheme(typography = fineControlTypography()) {
                        CompanionWindowPicker(overview, true, actions::add, {}, compact = docked)
                    }
                }
            }
            try {
                scene.draw("picker-overview-$width-$scale-$docked")
                assertFalse(scene.nodes().any { it.named(l10n(Res.string.session_tile, "camera.rs")) })
                if (!docked) {
                    assertFalse(scene.nodes().any { it.text(l10n(Res.string.desktop_workspace_maps)) })
                    assertTrue(scene.nodes().any { it.named(l10n(Res.string.session_open, "camera.rs", "Neovim")) })
                    continue
                }
                val maps = scene.nodes().single {
                    it.text(l10n(Res.string.desktop_workspace_maps)) && it.config.getOrNull(SemanticsActions.OnClick) != null
                }
                maps.config[SemanticsActions.OnClick].action!!.invoke()
                scene.draw("picker-overview-expanded-$width-$scale")
                val header = scene.nodes().single { node ->
                    node.config.getOrNull(SemanticsProperties.ContentDescription)?.any {
                        it.startsWith("Workspace 1,")
                    } == true &&
                        node.config.getOrNull(SemanticsActions.OnClick) != null
                }
                assertTrue(header.boundsInRoot.height >= 48f, "Workspace switching needs a complete touch target at $width, scale $scale")
                assertTrue(header.boundsInRoot.left >= 0f && header.boundsInRoot.right <= width)
                val tile = scene.nodes().single { it.named(l10n(Res.string.session_tile, "camera.rs")) }
                assertTrue(
                    tile.boundsInRoot.width >= 48f && tile.boundsInRoot.height >= 48f,
                    "The compact map must retain usable window targets at $width, scale $scale",
                )
                assertTrue(tile.boundsInRoot.top >= 0f && tile.boundsInRoot.bottom <= 844f)
                header.config[SemanticsActions.OnClick].action!!.invoke()
                assertEquals(listOf(DesktopCompanionAction("workspace", "1").scopedTo(overview)), actions)
            } finally {
                scene.close()
            }
        }
    }

    @Test fun windowsFeedbackFitsLargeTextWithoutMovingRowsOrChangingSelectionCallbacks() {
        for (scale in listOf(1f, 2f)) {
            var snapshot by mutableStateOf(fineControlFixture())
            var enabled by mutableStateOf(true)
            val actions = mutableListOf<DesktopCompanionAction>()
            var confirmed = 0
            val scene = ImageComposeScene(640, 844, Density(1f, scale)) {
                LuminaTheme(darkTheme = true) {
                    MaterialTheme(typography = fineControlTypography()) {
                        FineControlToolPanel(640.dp, 844.dp, onDismiss = {}) {
                            CompanionWindowPicker(snapshot, enabled, actions::add, {}, onFocused = { confirmed++ })
                        }
                    }
                }
            }
            var frameTime = System.nanoTime()
            fun settle() {
                repeat(40) {
                    Snapshot.sendApplyNotifications()
                    frameTime += 16_666_667L
                    scene.render(frameTime).close()
                }
            }
            fun search() = scene.nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
            fun row() = scene.nodes().single { it.named(l10n(Res.string.session_open, "Host logs", "Ghostty")) }
            try {
                settle()
                search().config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("Host logs"))
                settle()
                assertTrue(actions.isEmpty(), "Local window search must not send a host action")
                val searchBefore = search().boundsInRoot
                val rowBefore = row().boundsInRoot
                assertTrue(rowBefore.width >= 48f && rowBefore.height >= 48f)
                assertTrue(rowBefore.top >= 0f && rowBefore.bottom <= 844f)
                row().config[SemanticsActions.OnClick].action!!.invoke()
                settle()
                assertEquals("d", actions.single().target)
                assertEquals(0, confirmed, "Selection must wait for the host")
                enabled = false
                settle()
                val feedback = scene.semanticsOwners.flatMap { descendants(it.unmergedRootSemanticsNode) }.single {
                    it.text(l10n(Res.string.fine_controls_unavailable)) &&
                        it.config.getOrNull(SemanticsActions.GetTextLayoutResult) != null
                }
                val layouts = mutableListOf<TextLayoutResult>()
                assertTrue(feedback.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts))
                val layout = layouts.single()
                println(
                    "Windows feedback scale=$scale lineTop=${layout.getLineTop(0)} lineBottom=${layout.getLineBottom(0)} " +
                        "layoutHeight=${layout.size.height} paragraphHeight=${layout.multiParagraph.height} " +
                        "visibleBounds=${feedback.boundsInRoot} lineHeight=${layout.layoutInput.style.lineHeight} " +
                        "lineHeightStyle=${layout.layoutInput.style.lineHeightStyle} overflowHeight=${layout.didOverflowHeight}",
                )
                assertEquals(1, layout.lineCount)
                assertFalse(layout.didOverflowHeight, "Font scale $scale must not vertically clip the actual status text")
                // First/last-line leading may be trimmed outside the visible text box.
                // Check the actual laid-out text height, rather than its typographic leading.
                assertTrue(
                    layout.size.height <= feedback.boundsInRoot.height &&
                        feedback.boundsInRoot.top >= 0f &&
                        feedback.boundsInRoot.bottom <= 844f,
                    "Font scale $scale must contain the complete feedback layout: ${feedback.boundsInRoot}",
                )
                assertEquals(searchBefore, search().boundsInRoot, "A failure must not shift the local search")
                assertEquals(rowBefore, row().boundsInRoot, "A failure must not shift the window under the pointer")
                assertEquals(1, actions.size, "A denial must not retry the host action by itself")
                assertEquals(0, confirmed, "A denial cannot confirm focus")
                enabled = true
                settle()
                row().config[SemanticsActions.OnClick].action!!.invoke()
                settle()
                assertEquals(2, actions.size, "An explicit retry sends one additional request")
                assertEquals("d", actions.last().target)
                snapshot = snapshot.copy(revision = 2, windows = snapshot.windows.map { it.copy(focused = it.address == "d") })
                settle()
                assertEquals(1, confirmed, "A fresh host observation confirms the retried selection once")
                assertEquals(2, actions.size, "Host observations must not echo another action")
                assertEquals(searchBefore, search().boundsInRoot)
                assertEquals(rowBefore, row().boundsInRoot)
            } finally {
                scene.close()
            }
        }
    }

    @Test fun desktopWindowsOverlayRetainsTheFullSizeScreen() {
        var mounts = 0
        var disposals = 0
        val scene = ImageComposeScene(1280, 720, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                SessionControlDeck(
                    true, fineControlFixture(), false, null, false,
                    onRefresh = {}, onDismiss = {}, onDisconnect = {}, onInvokeAction = {}, fullScreen = true,
                    hostName = "Studio", sunshineVideoEnabled = true, videoSurface = {
                        DisposableEffect(Unit) {
                            mounts++
                            onDispose { disposals++ }
                        }
                        FineControlReviewFrame()
                    },
                )
            }
        }
        try {
            scene.draw("desktop-reference-comparison")
            val beforeWindows = scene.nodes().single { it.named(l10n(Res.string.ui_remote_desktop_video_3d41ec)) }.boundsInRoot
            // The sidebar is opt-in now (RVW-S): open it the way a person does.
            scene.nodes().single { it.text(l10n(Res.string.fine_windows)) && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("desktop-sidebar-open")
            val screen = scene.nodes().single { it.named(l10n(Res.string.ui_remote_desktop_video_3d41ec)) }.boundsInRoot
            // Windows overlays the picture without changing native surface size.
            val pickerRows = scene.nodes().filter {
                it.config.getOrNull(SemanticsProperties.ContentDescription)
                    ?.any { d -> d.startsWith("Open ") } == true
            }
            assertTrue(pickerRows.isNotEmpty(), "sidebar shows window rows")
            assertEquals(beforeWindows, screen, "Opening Windows must not resize or relocate the video")
            assertEquals(1280f, screen.width)
            assertTrue(screen.height > 600f, "Video uses the space previously occupied by the dock")
            scene.nodes().single { it.named(l10n(Res.string.session_full_screen)) }.config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("desktop-full-screen")
            scene.draw("desktop-full-screen-settled")
            scene.nodes().single { it.named(l10n(Res.string.session_exit_full_screen)) }.config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("desktop-full-screen-exit")
            assertEquals(1, mounts, "Full-screen changes must retain the decoder surface")
            assertEquals(0, disposals)
        } finally {
            scene.close()
        }
    }

    @Test fun fullScreenSurvivesControlsOverlayAndExitsOnlyExplicitly() {
        val scene = ImageComposeScene(1280, 720, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                SessionControlDeck(
                    true, fineControlFixture(), false, null, false,
                    onRefresh = {}, onDismiss = {}, onDisconnect = {}, onInvokeAction = {}, fullScreen = true,
                    hostName = "Studio", sunshineVideoEnabled = true, videoSurface = {},
                )
            }
        }
        try {
            scene.draw("immersive-before")
            scene.nodes().single { it.named(l10n(Res.string.session_full_screen)) }.config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("immersive-entered")
            scene.draw("immersive-entered-settled")
            // Controls open OVER the picture (RVW-T): full screen survives them.
            scene.nodes().single {
                it.named(l10n(Res.string.session_show_window_controls))
            }.config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("immersive-controls-open")
            scene.draw("immersive-controls-open-settled")
            assertTrue(scene.nodes().none { it.named(l10n(Res.string.session_full_screen)) }, "Opening controls must not leave full screen")
            assertTrue(
                scene.nodes().single {
                    it.text(l10n(Res.string.session_hide)) && it.config.getOrNull(SemanticsActions.OnClick) != null
                }.boundsInRoot.height >= 48f,
            )
            // Closing the overlay returns to the same full-screen view, not to the framed deck.
            scene.nodes().single { it.text(l10n(Res.string.session_hide)) && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("immersive-controls-closed")
            scene.draw("immersive-controls-closed-settled")
            assertTrue(scene.nodes().any { it.named(l10n(Res.string.session_exit_full_screen)) }, "Closing controls must stay full screen")
            // Leaving full screen is its own explicit action.
            scene.nodes().single { it.named(l10n(Res.string.session_exit_full_screen)) }.config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("immersive-exited")
            scene.draw("immersive-exited-settled")
            assertTrue(scene.nodes().any { it.named(l10n(Res.string.session_full_screen)) }, "Explicit exit returns the framed header")
        } finally {
            scene.close()
        }
    }

    @Test fun sessionToolbarFitsPhoneLandscapeAndLargeText() {
        for ((width, height, scale) in listOf(Triple(360, 640, 1f), Triple(390, 844, 2f), Triple(844, 390, 1.5f))) {
            val scene = ImageComposeScene(width, height, Density(1f, scale)) {
                LuminaTheme(darkTheme = true) {
                    SessionControlDeck(
                        true, fineControlFixture(), false, null, false,
                        onRefresh = {}, onDismiss = {}, onDisconnect = {}, onInvokeAction = {}, fullScreen = true,
                        hostName = "Studio", sunshineVideoEnabled = true, videoSurface = {},
                    )
                }
            }
            try {
                scene.draw("toolbar-$width-$scale")
                listOf(l10n(Res.string.fine_windows), "Tools", l10n(Res.string.common_more)).forEach { label ->
                    val control = scene.nodes().single {
                        descendants(it).any { child -> child.text(label) || child.named(label) } &&
                            it.config.getOrNull(SemanticsActions.OnClick) != null
                    }
                    val bounds = control.boundsInRoot
                    assertTrue(bounds.width >= 30f && bounds.height >= 30f, "$label must keep a full target")
                    assertTrue(bounds.left >= 0f && bounds.right <= width && bounds.bottom <= height, "$label must remain in view")
                }
            } finally {
                scene.close()
            }
        }
    }

    @Test fun desktopToolsAreBoundedAndRetainTheRemoteSurface() {
        var mounts = 0
        var disposals = 0
        val actions = mutableListOf<DesktopCompanionAction>()
        val scene = ImageComposeScene(1280, 720, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                SessionControlDeck(
                    true, fineControlFixture(), false, null, false,
                    onRefresh = {}, onDismiss = {}, onDisconnect = {}, onInvokeAction = actions::add, fullScreen = true,
                    hostName = "Studio", sunshineVideoEnabled = true, videoSurface = {
                        DisposableEffect(Unit) {
                            mounts++
                            onDispose { disposals++ }
                        }
                    },
                )
            }
        }
        try {
            scene.draw("tools-closed")
            val videoBounds = scene.nodes().single { it.named(l10n(Res.string.ui_remote_desktop_video_3d41ec)) }.boundsInRoot
            assertFalse(
                scene.nodes().any {
                    it.named(l10n(Res.string.session_choose_a_window))
                },
                "Desktop window names belong in Windows, not over the video",
            )
            val dock = scene.nodes().single { it.text("Tools") && it.config.getOrNull(SemanticsActions.OnClick) != null }.boundsInRoot
            assertTrue(
                dock.height >= 30f && dock.left >= 0f && dock.right <= 1280f,
                "The menu launcher has a complete target in the session header",
            )
            scene.nodes().single { it.text("Tools") && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("tools-menu")
            assertTrue(
                scene.nodes().any {
                    it.text(l10n(Res.string.ui_menu_57f5f5)) && it.config.getOrNull(SemanticsProperties.Selected) == true
                },
                "The launcher opens the Omarchy menu",
            )
            assertFalse(scene.nodes().any { it.text("Performance comparison") }, "Benchmarks belong in Settings")
            scene.nodes().single { it.text(l10n(Res.string.ui_pinned_f93121)) && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("tools-controls-selected")
            val controlPanel = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.PaneTitle) ==
                    l10n(Res.string.session_session_tools)
            }
            assertTrue(controlPanel.boundsInRoot.height < 350f, "Empty Computer controls must wrap content, without a large blank footer")
            assertTrue(controlPanel.boundsInRoot.width > 0f, "The active panel must own a complete hit area")
            scene.nodes().single { it.text(l10n(Res.string.ui_menu_57f5f5)) && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("tools-apps-panel")
            val panel = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.PaneTitle) == l10n(Res.string.session_session_tools)
            }
            assertTrue(panel.boundsInRoot.width <= 461f, "Desktop tools must remain a bounded panel")
            assertTrue(panel.boundsInRoot.height <= 672f, "Tools must leave room around the remote canvas")
            assertEquals(videoBounds, scene.nodes().single { it.named(l10n(Res.string.ui_remote_desktop_video_3d41ec)) }.boundsInRoot)
            assertEquals(1, mounts)
            assertEquals(0, disposals, "Opening tools must not recreate the native video surface")
            scene.nodes().single { it.named(l10n(Res.string.session_close_menu)) }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("tools-dismissed")
            scene.nodes().single { it.text("Tools") && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("tools-reopened")
            assertTrue(
                scene.nodes().any { it.text(l10n(Res.string.ui_menu_57f5f5)) && it.config.getOrNull(SemanticsProperties.Selected) == true },
                "Tools restores the last selected Apps section",
            )
            scene.nodes().single { it.text(l10n(Res.string.ui_pinned_f93121)) && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("tools-controls-again")
            scene.nodes().single { it.named(l10n(Res.string.session_close_menu)) }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("tools-controls-dismissed")
            scene.nodes().single { it.text("Tools") && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("tools-controls-restored")
            assertTrue(
                scene.nodes().any {
                    it.text(l10n(Res.string.ui_menu_57f5f5)) && it.config.getOrNull(SemanticsProperties.Selected) == true
                },
                "The Omarchy menu launcher always opens Menu",
            )
            assertTrue(actions.isEmpty(), "Browsing tools is local")
        } finally {
            scene.close()
        }
    }

    @Test fun unavailableControlsExplainTheirReasonInsideToolsWithoutMovingVideoAndRefreshDoesNotRerunTheAction() {
        val failure = "Desktop controls are unavailable. Reconnect to continue."
        var error by mutableStateOf<String?>(null)
        var status by mutableStateOf<String?>(null)
        var refreshes = 0
        var hostRecovered = false
        val action = DesktopCompanionAction("menu_action", "launch.chatgpt")
        val actions = mutableListOf<DesktopCompanionAction>()
        val snapshot = fineControlFixture().copy(
            menu = listOf(DesktopCompanionMenuItem("chatgpt", label = "ChatGPT", action = action)),
        )
        val scene = ImageComposeScene(1280, 720, Density(1f)) {
            LuminaTheme {
                SessionControlDeck(
                    true, snapshot, false, error, false,
                    onRefresh = {
                        refreshes++
                        if (hostRecovered) error = null
                    }, onDismiss = {}, onDisconnect = {},
                    onInvokeAction = {
                        actions += it
                        error = failure
                        status = "Action failed"
                    },
                    actionStatus = status, fullScreen = true, sunshineVideoEnabled = true, videoSurface = {},
                    sunshineState = com.lumina.engine.sunshine.SunshineStreamState(
                        phase = com.lumina.engine.sunshine.SunshineStreamPhase.STREAMING,
                    ),
                )
            }
        }
        fun settle() = repeat(3) {
            Snapshot.sendApplyNotifications()
            scene.render().close()
        }
        fun click(node: SemanticsNode) {
            node.config[SemanticsActions.OnClick].action!!.invoke()
            settle()
        }
        fun expectNode(predicate: (SemanticsNode) -> Boolean): SemanticsNode {
            val found = scene.nodes().filter(predicate)
            assertEquals(1, found.size, "Expected one control; current semantics: " + scene.nodes().map { it.config })
            return found.single()
        }
        try {
            settle()
            val videoBounds = expectNode { it.named(l10n(Res.string.ui_remote_desktop_video_3d41ec)) }.boundsInRoot
            click(expectNode { it.text("Tools") && it.config.getOrNull(SemanticsActions.OnClick) != null })
            click(expectNode { it.text(l10n(Res.string.ui_menu_57f5f5)) && it.config.getOrNull(SemanticsActions.OnClick) != null })
            click(expectNode { it.named("Run ChatGPT") })
            assertEquals(listOf(action), actions)
            // Launch returns to the picture. Reopening the menu must retain
            // the failed action's explanation and offer a metadata refresh.
            click(expectNode { it.text("Tools") && it.config.getOrNull(SemanticsActions.OnClick) != null })
            assertEquals(
                videoBounds,
                expectNode { it.named(l10n(Res.string.ui_remote_desktop_video_3d41ec)) }.boundsInRoot,
                "An active error must not move the video before metadata refresh",
            )
            val panel = expectNode { it.config.getOrNull(SemanticsProperties.PaneTitle) == l10n(Res.string.session_session_tools) }
            val reason = descendants(panel).single { it.text(failure) }
            assertTrue(panel.boundsInRoot.contains(reason.boundsInRoot.center), "The actual action error must be visible inside Tools")
            assertFalse(scene.nodes().any { it.text("Action failed") }, "The generic feedback must not sit behind the modal")
            click(expectNode { it.named(l10n(Res.string.session_close_menu)) })
            assertEquals(videoBounds, expectNode { it.named(l10n(Res.string.ui_remote_desktop_video_3d41ec)) }.boundsInRoot)
            assertTrue(scene.nodes().any { it.text(failure) }, "Availability feedback stays accessible over the retained video")
            expectNode {
                it.config.getOrNull(SemanticsProperties.TestTag) == "session-more"
            }.config[SemanticsActions.OnClick].action!!.invoke()
            settle()
            expectNode {
                it.text(l10n(Res.string.ui_view_69bd4e)) && it.config.getOrNull(SemanticsActions.OnClick) != null
            }.config[SemanticsActions.OnClick].action!!.invoke()
            settle()
            assertTrue(
                expectNode {
                    it.text(l10n(Res.string.on_screen_keyboard)) && it.config.getOrNull(SemanticsActions.OnClick) != null
                }.config.contains(SemanticsProperties.Disabled),
            )
            repeat(2) {
                scene.sendKeyEvent(KeyEvent(Key.Escape, KeyEventType.KeyDown))
                scene.sendKeyEvent(KeyEvent(Key.Escape, KeyEventType.KeyUp))
                settle()
            }
            click(expectNode { it.text("Tools") && it.config.getOrNull(SemanticsActions.OnClick) != null })
            val refresh = expectNode {
                it.text(l10n(Res.string.ui_refresh_controls_24873c)) && it.config.getOrNull(SemanticsActions.OnClick) != null
            }
            // Background polls keep observing the outage until the host recovers.
            hostRecovered = true
            val beforeRefresh = refreshes
            refresh.config[SemanticsActions.OnClick].action!!.invoke()
            assertEquals(beforeRefresh + 1, refreshes)
            settle()
            assertFalse(scene.nodes().any { it.text(failure) })
            assertEquals(listOf(action), actions, "Refreshing metadata must never rerun a command")
            assertEquals(videoBounds, expectNode { it.named(l10n(Res.string.ui_remote_desktop_video_3d41ec)) }.boundsInRoot)
        } finally {
            scene.close()
        }
    }

    @Test fun deniedAppFeedbackKeepsKeyboardAndWindowsUsableWithoutRefresh() {
        val failure = "This device is not allowed to open apps. Extend its app access on the computer."
        var status by mutableStateOf<String?>(null)
        var failed by mutableStateOf(false)
        val launch = DesktopCompanionAction("menu_action", "launch.chatgpt")
        val actions = mutableListOf<DesktopCompanionAction>()
        val input = mutableListOf<SunshineInputEvent>()
        val snapshot = fineControlFixture().copy(
            menu = listOf(DesktopCompanionMenuItem("chatgpt", label = "ChatGPT", action = launch)),
        )
        val scene = ImageComposeScene(1280, 720, Density(1f)) {
            LuminaTheme {
                SessionControlDeck(
                    true, snapshot, false, null, false,
                    onRefresh = {}, onDismiss = {}, onDisconnect = {},
                    onInvokeAction = {
                        actions += it
                        status = failure
                        failed = true
                    },
                    actionStatus = status, actionFailed = failed,
                    sessionInputAvailable = true, onSessionInput = { input += it },
                    fullScreen = true, sunshineVideoEnabled = true, videoSurface = {}, reduceMotion = true,
                )
            }
        }
        fun settle() = repeat(3) {
            Snapshot.sendApplyNotifications()
            scene.render()
        }
        fun click(node: SemanticsNode) {
            assertNull(node.config.getOrNull(SemanticsProperties.Disabled))
            node.config[SemanticsActions.OnClick].action!!.invoke()
            settle()
        }
        fun clickText(label: String) {
            if (label == l10n(Res.string.common_keyboard)) {
                clickText(l10n(Res.string.common_more))
                clickText(l10n(Res.string.ui_view_69bd4e))
                clickText(l10n(Res.string.on_screen_keyboard))
                return
            }
            click(scene.nodes().single { (it.text(label) || it.named(label)) && it.config.getOrNull(SemanticsActions.OnClick) != null })
        }
        try {
            settle()
            val videoBounds = scene.nodes().single { it.named(l10n(Res.string.ui_remote_desktop_video_3d41ec)) }.boundsInRoot
            clickText("Tools")
            val menuBounds = scene.nodes().single { it.named("Run ChatGPT") }.boundsInRoot
            click(scene.nodes().single { it.named("Run ChatGPT") })
            assertEquals(listOf(launch), actions)
            val panel = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.PaneTitle) == l10n(Res.string.session_session_tools)
            }
            val reason = descendants(panel).single { it.text(failure) }
            assertTrue(panel.boundsInRoot.contains(reason.boundsInRoot.center))
            assertEquals(menuBounds, scene.nodes().single { it.named("Run ChatGPT") }.boundsInRoot)
            assertEquals(videoBounds, scene.nodes().single { it.named(l10n(Res.string.ui_remote_desktop_video_3d41ec)) }.boundsInRoot)
            assertFalse(
                scene.nodes().any {
                    it.text(l10n(Res.string.ui_refresh_controls_24873c))
                },
                "A leaf refusal does not require reconnecting controls",
            )
            click(scene.nodes().single { it.named(l10n(Res.string.session_close_menu)) })
            clickText(l10n(Res.string.common_keyboard))
            // Dismissing the modal restores hover at the cursor; keyboard keycaps themselves must not steer/click the remote.
            input.clear()
            click(
                scene.nodes().single {
                    it.named(l10n(Res.string.session_escape)) && it.config.getOrNull(SemanticsActions.OnClick) != null
                },
            )
            assertEquals(listOf<SunshineInputEvent>(SunshineInputEvent.Key(0x1B, true), SunshineInputEvent.Key(0x1B, false)), input)
            click(scene.nodes().single { it.named(l10n(Res.string.companion_close_keyboard)) })
            clickText(l10n(Res.string.fine_windows))
            click(scene.nodes().single { it.named(l10n(Res.string.session_open, "Project terminal", "Ghostty")) })
            assertEquals(listOf(launch, DesktopCompanionAction("focus_window", "b").scopedTo(snapshot)), actions)
            assertEquals(videoBounds, scene.nodes().single { it.named(l10n(Res.string.ui_remote_desktop_video_3d41ec)) }.boundsInRoot)
        } finally {
            scene.close()
        }
    }

    @Test fun overflowEscapeClosesLocallyAndPointerSelectionBelongsToTheRow() {
        val input = mutableListOf<SunshineInputEvent>()
        val actions = mutableListOf<DesktopCompanionAction>()
        val native = NativeDeckVideo(
            enabled = true, changing = false, live = true, connected = true, error = null,
            width = 1280, height = 720, touchMode = false, audioSupported = false, audioEnabled = false,
            onEnabledChange = {}, onTouchModeChange = {}, onFit = {}, onToggleAudio = {}, surface = {},
        )
        val scene = ImageComposeScene(1280, 720, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                SessionControlDeck(
                    true, fineControlFixture(), false, null, false,
                    onRefresh = {}, onDismiss = {}, onDisconnect = {}, onInvokeAction = actions::add,
                    fullScreen = true, hostName = "Studio", sessionInputAvailable = true, onSessionInput = { input.addAll(it) },
                    nativeVideo = native,
                )
            }
        }
        try {
            scene.draw("overflow-before")
            scene.nodes().single { it.named(l10n(Res.string.common_more)) }.config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("overflow-open")
            repeat(3) {
                Snapshot.sendApplyNotifications()
                scene.render(System.nanoTime())
            }
            assertFalse(
                scene.nodes().any {
                    it.text(l10n(Res.string.session_trackpad))
                },
                "Pointer choices stay inside their section",
            )
            scene.nodes().single { it.text(l10n(Res.string.sui_pointer_mode)) && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("overflow-pointer")
            val trackpad = scene.nodes().single {
                it.text(l10n(Res.string.session_trackpad)) &&
                    it.config.getOrNull(SemanticsProperties.Selected) != null
            }
            val touch = scene.nodes().single {
                it.text(l10n(Res.string.sui_pointer_tap_to_click)) &&
                    it.config.getOrNull(SemanticsProperties.Selected) != null
            }
            assertTrue(trackpad.config[SemanticsProperties.Selected])
            assertFalse(touch.config[SemanticsProperties.Selected])
            assertFalse(
                scene.nodes().any {
                    it.named(l10n(Res.string.settings_selected))
                },
                "A decorative check must not be exposed as an unrelated row",
            )
            assertTrue(
                scene.nodes().any { it.config.getOrNull(SemanticsProperties.Focused) == true },
                "An open menu must have local keyboard focus before a row is selected",
            )
            scene.sendKeyEvent(KeyEvent(Key.Escape, KeyEventType.KeyDown))
            scene.sendKeyEvent(KeyEvent(Key.Escape, KeyEventType.KeyUp))
            // Material retains its popup during the exit transition. Advance
            // frames and apply its completion before checking disposal.
            val start = System.nanoTime()
            repeat(60) { frame ->
                Snapshot.sendApplyNotifications()
                scene.render(start + frame * 16_000_000L)
            }
            assertFalse(scene.nodes().any { it.text(l10n(Res.string.session_trackpad)) }, "Escape returns to the parent menu")
            assertTrue(scene.nodes().any { it.text(l10n(Res.string.settings_title)) }, "The parent menu remains open")
            scene.sendKeyEvent(KeyEvent(Key.Escape, KeyEventType.KeyDown))
            scene.sendKeyEvent(KeyEvent(Key.Escape, KeyEventType.KeyUp))
            repeat(60) { frame ->
                Snapshot.sendApplyNotifications()
                scene.render(start + (60 + frame) * 16_000_000L)
            }
            assertFalse(
                scene.nodes().any {
                    it.text(l10n(Res.string.settings_title))
                },
                "A second Escape closes the menu before reaching the remote",
            )
            assertTrue(input.isEmpty())
            assertTrue(actions.isEmpty())
        } finally {
            scene.close()
        }
    }

    @Test fun groupedSessionMenuKeepsBrowsingLocalAndRoutesCaptureAndSettings() {
        val captures = mutableListOf<Boolean>()
        var settings = 0
        var fits = 0
        val actions = mutableListOf<DesktopCompanionAction>()
        var live by mutableStateOf(true)
        val scene = ImageComposeScene(1280, 720, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                SessionControlDeck(
                    true, fineControlFixture(), false, null, false,
                    onRefresh = {}, onDismiss = {}, onDisconnect = {}, onInvokeAction = actions::add,
                    fullScreen = true, sessionInputAvailable = true,
                    onScreenshot = captures::add, onOpenSettings = { settings++ },
                    nativeVideo = NativeDeckVideo(
                        enabled = true, changing = false, live = live, connected = true, error = null,
                        width = 1280, height = 720, touchMode = false, audioSupported = true, audioEnabled = false,
                        onEnabledChange = {}, onTouchModeChange = {}, onFit = { fits++ }, onToggleAudio = {}, surface = {},
                    ),
                )
            }
        }
        fun activate(label: String) {
            scene.nodes().single { (it.text(label) || it.named(label)) && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("session-menu-${label.lowercase().replace(' ', '-')}")
        }
        try {
            scene.draw("session-menu-before")
            val bounds = scene.nodes().single { it.named(l10n(Res.string.ui_remote_desktop_video_3d41ec)) }.boundsInRoot
            activate(l10n(Res.string.common_more))
            listOf(
                l10n(Res.string.ui_view_69bd4e),
                l10n(Res.string.ui_capture_share_3da814),
                l10n(Res.string.sui_pointer_mode),
                l10n(Res.string.settings_title),
                l10n(Res.string.session_reconnect),
                l10n(Res.string.common_disconnect),
            ).forEach { label ->
                assertTrue(scene.nodes().any { it.text(label) }, "Root contains $label")
            }
            listOf(
                "Actions",
                "Menu",
                "Save screenshot",
                "Copy screenshot",
                "Touch mode",
                "Fullscreen window",
                "Float window",
            ).forEach { label ->
                assertFalse(scene.nodes().any { it.text(label) }, "Root must not be overloaded with $label")
            }
            activate(l10n(Res.string.ui_capture_share_3da814))
            assertTrue(captures.isEmpty())
            activate(l10n(Res.string.ui_save_screenshot_e56ce5))
            assertEquals(listOf(false), captures)
            activate(l10n(Res.string.common_more))
            assertFalse(scene.nodes().any { it.text(l10n(Res.string.ui_copy_screenshot_b4de2a)) }, "Reopening starts at the root")
            activate(l10n(Res.string.ui_capture_share_3da814))
            activate(l10n(Res.string.ui_copy_screenshot_b4de2a))
            assertEquals(listOf(false, true), captures, "Save and copy remain distinct callbacks")
            live = false
            scene.draw("session-menu-video-unavailable")
            activate(l10n(Res.string.common_more))
            activate(l10n(Res.string.ui_capture_share_3da814))
            val save = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.StateDescription) ==
                    "Unavailable: Live video is not streaming." &&
                    it.text(l10n(Res.string.ui_save_screenshot_e56ce5))
            }
            assertTrue(save.config.getOrNull(SemanticsProperties.Disabled) != null, "Stalled capture remains disabled")
            assertTrue(
                scene.nodes().any {
                    it.text(l10n(Res.string.companion_video_not_streaming))
                },
                "The unavailable reason is visible",
            )
            activate(l10n(Res.string.ui_capture_share_3da814)) // The section heading returns to its parent.
            activate(l10n(Res.string.ui_view_69bd4e))
            assertFalse(
                scene.nodes().any {
                    it.text(l10n(Res.string.session_full_screen))
                },
                "Wide headers already have the full-screen button",
            )
            activate(l10n(Res.string.ui_fit_desktop_264c45))
            assertEquals(1, fits)
            activate(l10n(Res.string.common_more))
            activate(l10n(Res.string.settings_title))
            assertEquals(1, settings)
            assertTrue(actions.isEmpty(), "Menu navigation must not send remote commands")
            assertEquals(bounds, scene.nodes().single { it.named(l10n(Res.string.ui_remote_desktop_video_3d41ec)) }.boundsInRoot)
        } finally {
            scene.close()
        }
    }

    @Test fun windowSwipeCommitsOnlyOnReleaseAndRejectsReplacedGeneration() {
        var snapshot by mutableStateOf(fineControlFixture())
        val actions = mutableListOf<DesktopCompanionAction>()
        val scene = ImageComposeScene(390, 120, Density(1f)) {
            LuminaTheme { CompanionWindowCarousel(snapshot, true, actions::add) }
        }
        try {
            scene.draw("strip-before-swipe")
            val start = scene.nodes().single { it.named(l10n(Res.string.session_choose_a_window)) }.boundsInRoot.center
            fun pointer(type: PointerEventType, x: Float) = scene.sendPointerEvent(type, start + Offset(x, 0f), type = PointerType.Touch)
            pointer(PointerEventType.Press, 0f)
            pointer(PointerEventType.Move, -85f)
            assertTrue(actions.isEmpty())
            pointer(PointerEventType.Release, -85f)
            assertEquals("b", actions.single().target)
            actions.clear()
            pointer(PointerEventType.Press, 0f)
            pointer(PointerEventType.Move, -85f)
            snapshot = snapshot.copy(generation = 2)
            scene.draw("strip-new-generation")
            pointer(PointerEventType.Release, -85f)
            assertTrue(actions.isEmpty(), "A gesture must never cross a host generation")
        } finally {
            scene.close()
        }
    }

    @Test fun adaptiveSessionKeepsPickerSearchAcrossSidebarAndPhoneOverlay() {
        var width by mutableStateOf(1100)
        val actions = mutableListOf<DesktopCompanionAction>()
        val scene = ImageComposeScene(1200, 900, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                Box(Modifier.width(width.dp).height(844.dp)) {
                    SessionControlDeck(
                        true, fineControlFixture(), false, null, false,
                        onRefresh = {}, onDismiss = {}, onDisconnect = {}, onInvokeAction = actions::add,
                        fullScreen = true, hostName = "Studio", sunshineVideoEnabled = true, videoSurface = { FineControlReviewFrame() },
                    )
                }
            }
        }
        try {
            scene.draw("session-desktop")
            // The sidebar is opt-in now (RVW-S): its search is the desktop search field.
            scene.nodes().single { it.text(l10n(Res.string.fine_windows)) && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("session-sidebar-open")
            scene.nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
                .config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("terminal"))
            scene.draw("session-search")
            width = 390
            scene.draw("session-phone")
            assertEquals(
                "terminal",
                scene.nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
                    .config[SemanticsProperties.EditableText].text,
                "Resizing retains the open Windows panel and its search",
            )
            // Windows remains open across resize; test closing and reopening it explicitly.
            scene.nodes().single { it.text(l10n(Res.string.fine_windows)) && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("session-phone-picker-closed")
            scene.nodes().single { it.text(l10n(Res.string.fine_windows)) && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("session-phone-picker")
            assertEquals(
                "terminal",
                scene.nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
                    .config[SemanticsProperties.EditableText].text,
            )
            assertTrue(actions.isEmpty(), "Resizing and opening tools must not send host actions")
        } finally {
            scene.close()
        }
    }

    @Test fun keyboardHasArrowsAndBalancedChordsWithoutSendingLocalDraft() {
        for ((width, height, scale) in listOf(Triple(360, 640, 1f), Triple(390, 844, 1.5f), Triple(844, 390, 1f))) {
            val sent = mutableListOf<List<SunshineInputEvent>>()
            var target by mutableStateOf("a")
            var composedTarget: String? = null
            val scene = ImageComposeScene(width, height, Density(1f, scale)) {
                LuminaTheme(darkTheme = true) {
                    Surface(Modifier.fillMaxSize()) {
                        Column {
                            val currentTarget = target
                            SideEffect { composedTarget = currentTarget }
                            CompanionStreamKeyboard(true, "Olá 世界 🙂", {
                            }, onDismiss = {}, onInput = {}, onChord = sent::add, targetKey = currentTarget)
                        }
                    }
                }
            }
            fun key(name: String) = scene.nodes().single { it.named(name) && it.config.getOrNull(SemanticsActions.OnClick) != null }
            try {
                scene.draw("keyboard-$width-$scale")
                listOf(
                    l10n(Res.string.session_arrow_left),
                    l10n(Res.string.session_arrow_down),
                    l10n(Res.string.session_arrow_up),
                    l10n(Res.string.session_arrow_right),
                ).forEach { name ->
                    val bounds = key(name).boundsInRoot
                    assertTrue(bounds.width >= 48f && bounds.height >= 48f, "$name must have a full touch target")
                    assertTrue(bounds.left >= 0f && bounds.right <= width && bounds.bottom <= height)
                }
                key(l10n(Res.string.sui_key_ctrl)).config[SemanticsActions.OnClick].action!!.invoke()
                scene.draw("keyboard-ctrl-$width")
                key(l10n(Res.string.sui_key_super)).config[SemanticsActions.OnClick].action!!.invoke()
                scene.draw("keyboard-chord-$width")
                key(l10n(Res.string.session_arrow_right)).config[SemanticsActions.OnClick].action!!.invoke()
                scene.draw("keyboard-sent-$width")
                assertEquals(RemoteKeySelection(setOf(RemoteModifier.Ctrl, RemoteModifier.Super)).chord(0x27), sent.single())
                assertFalse(key(l10n(Res.string.sui_key_ctrl)).config[SemanticsProperties.Selected])
                key(l10n(Res.string.session_enter)).config[SemanticsActions.OnClick].action!!.invoke()
                assertEquals(streamKeyChord(0x0D), sent.last(), "Enter is never the draft submission")
                key(l10n(Res.string.sui_key_alt)).config[SemanticsActions.OnClick].action!!.invoke()
                scene.draw("keyboard-alt-$width")
                target = "b"
                // Target resets are synchronous in composition. Await that actual
                // composition, not the selected-state assertion, before reading semantics.
                val targetDeadline = System.nanoTime() + 1_000_000_000L
                while (composedTarget != "b" && System.nanoTime() < targetDeadline) {
                    Snapshot.sendApplyNotifications()
                    scene.render(System.nanoTime())
                    Thread.yield()
                }
                scene.draw("keyboard-new-target-$width")
                assertEquals("b", composedTarget, "The scene must compose the changed target before reading key semantics")
                assertFalse(key(l10n(Res.string.sui_key_alt)).config[SemanticsProperties.Selected])
                assertEquals(2, sent.size, "Local state and target changes must not send input")
            } finally {
                scene.close()
            }
        }
    }
}
