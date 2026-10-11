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
            value in setOf("Windows", "Tools", "Keyboard") &&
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
            scene.nodes().single { it.named("Options for Project terminal") }.config[SemanticsActions.OnClick].action!!.invoke()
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
            val row = scene.nodes().single { it.named("Open Host logs, Ghostty") }
            assertTrue(row.boundsInRoot.height >= 48f)
            val rowBefore = row.boundsInRoot
            row.config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("picker-pending")
            assertEquals(
                rowBefore,
                scene.nodes().single {
                    it.named("Open Host logs, Ghostty")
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
            fun row() = scene.nodes().single { it.named("Open Host logs, Ghostty") }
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
                    it.text("Window controls are unavailable.") &&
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
            val beforeWindows = scene.nodes().single { it.named("Remote desktop video") }.boundsInRoot
            // The sidebar is opt-in now (RVW-S): open it the way a person does.
            scene.nodes().single { it.text("Windows") && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("desktop-sidebar-open")
            val screen = scene.nodes().single { it.named("Remote desktop video") }.boundsInRoot
            // Windows overlays the picture without changing native surface size.
            val pickerRows = scene.nodes().filter {
                it.config.getOrNull(SemanticsProperties.ContentDescription)
                    ?.any { d -> d.startsWith("Open ") } == true
            }
            assertTrue(pickerRows.isNotEmpty(), "sidebar shows window rows")
            assertEquals(beforeWindows, screen, "Opening Windows must not resize or relocate the video")
            assertEquals(1280f, screen.width)
            assertTrue(screen.height > 600f, "Video uses the space previously occupied by the dock")
            scene.nodes().single { it.named("Full screen") }.config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("desktop-full-screen")
            scene.draw("desktop-full-screen-settled")
            scene.nodes().single { it.named("Exit full screen") }.config[SemanticsActions.OnClick].action!!.invoke()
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
            scene.nodes().single { it.named("Full screen") }.config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("immersive-entered")
            scene.draw("immersive-entered-settled")
            // Controls open OVER the picture (RVW-T): full screen survives them.
            scene.nodes().single { it.named("Show window controls") }.config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("immersive-controls-open")
            scene.draw("immersive-controls-open-settled")
            assertTrue(scene.nodes().none { it.named("Full screen") }, "Opening controls must not leave full screen")
            assertTrue(
                scene.nodes().single {
                    it.text("Hide") && it.config.getOrNull(SemanticsActions.OnClick) != null
                }.boundsInRoot.height >= 48f,
            )
            // Closing the overlay returns to the same full-screen view, not to the framed deck.
            scene.nodes().single { it.text("Hide") && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("immersive-controls-closed")
            scene.draw("immersive-controls-closed-settled")
            assertTrue(scene.nodes().any { it.named("Exit full screen") }, "Closing controls must stay full screen")
            // Leaving full screen is its own explicit action.
            scene.nodes().single { it.named("Exit full screen") }.config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("immersive-exited")
            scene.draw("immersive-exited-settled")
            assertTrue(scene.nodes().any { it.named("Full screen") }, "Explicit exit returns the framed header")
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
                listOf("Windows", "Tools", "More").forEach { label ->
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
            val videoBounds = scene.nodes().single { it.named("Remote desktop video") }.boundsInRoot
            assertFalse(scene.nodes().any { it.named("Choose a window") }, "Desktop window names belong in Windows, not over the video")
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
                    it.text("Menu") && it.config.getOrNull(SemanticsProperties.Selected) == true
                },
                "The launcher opens the Omarchy menu",
            )
            assertFalse(scene.nodes().any { it.text("Performance comparison") }, "Benchmarks belong in Settings")
            scene.nodes().single { it.text("Pinned") && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("tools-controls-selected")
            val controlPanel = scene.nodes().single { it.config.getOrNull(SemanticsProperties.PaneTitle) == "Session tools" }
            assertTrue(controlPanel.boundsInRoot.height < 350f, "Empty Computer controls must wrap content, without a large blank footer")
            assertTrue(controlPanel.boundsInRoot.width > 0f, "The active panel must own a complete hit area")
            scene.nodes().single { it.text("Menu") && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("tools-apps-panel")
            val panel = scene.nodes().single { it.config.getOrNull(SemanticsProperties.PaneTitle) == "Session tools" }
            assertTrue(panel.boundsInRoot.width <= 461f, "Desktop tools must remain a bounded panel")
            assertTrue(panel.boundsInRoot.height <= 672f, "Tools must leave room around the remote canvas")
            assertEquals(videoBounds, scene.nodes().single { it.named("Remote desktop video") }.boundsInRoot)
            assertEquals(1, mounts)
            assertEquals(0, disposals, "Opening tools must not recreate the native video surface")
            scene.nodes().single { it.named("Close menu") }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("tools-dismissed")
            scene.nodes().single { it.text("Tools") && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("tools-reopened")
            assertTrue(
                scene.nodes().any { it.text("Menu") && it.config.getOrNull(SemanticsProperties.Selected) == true },
                "Tools restores the last selected Apps section",
            )
            scene.nodes().single { it.text("Pinned") && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("tools-controls-again")
            scene.nodes().single { it.named("Close menu") }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("tools-controls-dismissed")
            scene.nodes().single { it.text("Tools") && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("tools-controls-restored")
            assertTrue(
                scene.nodes().any {
                    it.text("Menu") && it.config.getOrNull(SemanticsProperties.Selected) == true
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
                        error = null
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
            scene.render()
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
            val videoBounds = expectNode { it.named("Remote desktop video") }.boundsInRoot
            click(expectNode { it.text("Tools") && it.config.getOrNull(SemanticsActions.OnClick) != null })
            click(expectNode { it.text("Menu") && it.config.getOrNull(SemanticsActions.OnClick) != null })
            click(expectNode { it.named("Run ChatGPT") })
            assertEquals(listOf(action), actions)
            // Launch returns to the picture. Reopening the menu must retain
            // the failed action's explanation and offer a metadata refresh.
            click(expectNode { it.text("Tools") && it.config.getOrNull(SemanticsActions.OnClick) != null })
            assertEquals(
                videoBounds,
                expectNode { it.named("Remote desktop video") }.boundsInRoot,
                "An active error must not move the video before metadata refresh",
            )
            val panel = expectNode { it.config.getOrNull(SemanticsProperties.PaneTitle) == "Session tools" }
            val reason = descendants(panel).single { it.text(failure) }
            assertTrue(panel.boundsInRoot.contains(reason.boundsInRoot.center), "The actual action error must be visible inside Tools")
            assertFalse(scene.nodes().any { it.text("Action failed") }, "The generic feedback must not sit behind the modal")
            click(expectNode { it.named("Close menu") })
            assertEquals(videoBounds, expectNode { it.named("Remote desktop video") }.boundsInRoot)
            assertTrue(scene.nodes().any { it.text(failure) }, "Availability feedback stays accessible over the retained video")
            expectNode {
                it.config.getOrNull(SemanticsProperties.TestTag) == "session-more"
            }.config[SemanticsActions.OnClick].action!!.invoke()
            settle()
            expectNode {
                it.text("View") && it.config.getOrNull(SemanticsActions.OnClick) != null
            }.config[SemanticsActions.OnClick].action!!.invoke()
            settle()
            assertTrue(
                expectNode {
                    it.text("On-screen keyboard") && it.config.getOrNull(SemanticsActions.OnClick) != null
                }.config.contains(SemanticsProperties.Disabled),
            )
            repeat(2) {
                scene.sendKeyEvent(KeyEvent(Key.Escape, KeyEventType.KeyDown))
                scene.sendKeyEvent(KeyEvent(Key.Escape, KeyEventType.KeyUp))
                settle()
            }
            click(expectNode { it.text("Tools") && it.config.getOrNull(SemanticsActions.OnClick) != null })
            val beforeRefresh = refreshes
            click(expectNode { it.text("Refresh controls") && it.config.getOrNull(SemanticsActions.OnClick) != null })
            assertEquals(beforeRefresh + 1, refreshes)
            assertEquals(listOf(action), actions, "Refreshing metadata must never rerun a command")
            assertEquals(videoBounds, expectNode { it.named("Remote desktop video") }.boundsInRoot)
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
            if (label == "Keyboard") {
                clickText("More")
                clickText("View")
                clickText("On-screen keyboard")
                return
            }
            click(scene.nodes().single { (it.text(label) || it.named(label)) && it.config.getOrNull(SemanticsActions.OnClick) != null })
        }
        try {
            settle()
            val videoBounds = scene.nodes().single { it.named("Remote desktop video") }.boundsInRoot
            clickText("Tools")
            val menuBounds = scene.nodes().single { it.named("Run ChatGPT") }.boundsInRoot
            click(scene.nodes().single { it.named("Run ChatGPT") })
            assertEquals(listOf(launch), actions)
            val panel = scene.nodes().single { it.config.getOrNull(SemanticsProperties.PaneTitle) == "Session tools" }
            val reason = descendants(panel).single { it.text(failure) }
            assertTrue(panel.boundsInRoot.contains(reason.boundsInRoot.center))
            assertEquals(menuBounds, scene.nodes().single { it.named("Run ChatGPT") }.boundsInRoot)
            assertEquals(videoBounds, scene.nodes().single { it.named("Remote desktop video") }.boundsInRoot)
            assertFalse(scene.nodes().any { it.text("Refresh controls") }, "A leaf refusal does not require reconnecting controls")
            click(scene.nodes().single { it.named("Close menu") })
            clickText("Keyboard")
            // Dismissing the modal restores hover at the cursor; keyboard keycaps themselves must not steer/click the remote.
            input.clear()
            click(scene.nodes().single { it.named("Escape") && it.config.getOrNull(SemanticsActions.OnClick) != null })
            assertEquals(listOf<SunshineInputEvent>(SunshineInputEvent.Key(0x1B, true), SunshineInputEvent.Key(0x1B, false)), input)
            click(scene.nodes().single { it.named("Close keyboard") })
            clickText("Windows")
            click(scene.nodes().single { it.named("Open Project terminal, Ghostty") })
            assertEquals(listOf(launch, DesktopCompanionAction("focus_window", "b").scopedTo(snapshot)), actions)
            assertEquals(videoBounds, scene.nodes().single { it.named("Remote desktop video") }.boundsInRoot)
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
            scene.nodes().single { it.named("More") }.config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("overflow-open")
            repeat(3) {
                Snapshot.sendApplyNotifications()
                scene.render(System.nanoTime())
            }
            assertFalse(scene.nodes().any { it.text("Trackpad mode") }, "Pointer choices stay inside their section")
            scene.nodes().single { it.text("Pointer") && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("overflow-pointer")
            val trackpad = scene.nodes().single { it.text("Trackpad mode") && it.config.getOrNull(SemanticsProperties.Selected) != null }
            val touch = scene.nodes().single { it.text("Touch mode") && it.config.getOrNull(SemanticsProperties.Selected) != null }
            assertTrue(trackpad.config[SemanticsProperties.Selected])
            assertFalse(touch.config[SemanticsProperties.Selected])
            assertFalse(scene.nodes().any { it.named("Selected") }, "A decorative check must not be exposed as an unrelated row")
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
            assertFalse(scene.nodes().any { it.text("Trackpad mode") }, "Escape returns to the parent menu")
            assertTrue(scene.nodes().any { it.text("Settings") }, "The parent menu remains open")
            scene.sendKeyEvent(KeyEvent(Key.Escape, KeyEventType.KeyDown))
            scene.sendKeyEvent(KeyEvent(Key.Escape, KeyEventType.KeyUp))
            repeat(60) { frame ->
                Snapshot.sendApplyNotifications()
                scene.render(start + (60 + frame) * 16_000_000L)
            }
            assertFalse(scene.nodes().any { it.text("Settings") }, "A second Escape closes the menu before reaching the remote")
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
            val bounds = scene.nodes().single { it.named("Remote desktop video") }.boundsInRoot
            activate("More")
            listOf("View", "Capture & share", "Pointer", "Settings", "Reconnect", "Disconnect").forEach { label ->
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
            activate("Capture & share")
            assertTrue(captures.isEmpty())
            activate("Save screenshot")
            assertEquals(listOf(false), captures)
            activate("More")
            assertFalse(scene.nodes().any { it.text("Copy screenshot") }, "Reopening starts at the root")
            activate("Capture & share")
            activate("Copy screenshot")
            assertEquals(listOf(false, true), captures, "Save and copy remain distinct callbacks")
            live = false
            scene.draw("session-menu-video-unavailable")
            activate("More")
            activate("Capture & share")
            val save = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.StateDescription) ==
                    "Unavailable: Live video is not streaming." &&
                    it.text("Save screenshot")
            }
            assertTrue(save.config.getOrNull(SemanticsProperties.Disabled) != null, "Stalled capture remains disabled")
            assertTrue(scene.nodes().any { it.text("Live video is not streaming.") }, "The unavailable reason is visible")
            activate("Capture & share") // The section heading returns to its parent.
            activate("View")
            assertFalse(scene.nodes().any { it.text("Full screen") }, "Wide headers already have the full-screen button")
            activate("Fit desktop")
            assertEquals(1, fits)
            activate("More")
            activate("Settings")
            assertEquals(1, settings)
            assertTrue(actions.isEmpty(), "Menu navigation must not send remote commands")
            assertEquals(bounds, scene.nodes().single { it.named("Remote desktop video") }.boundsInRoot)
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
            val start = scene.nodes().single { it.named("Choose a window") }.boundsInRoot.center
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
            scene.nodes().single { it.text("Windows") && it.config.getOrNull(SemanticsActions.OnClick) != null }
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
            scene.nodes().single { it.text("Windows") && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw("session-phone-picker-closed")
            scene.nodes().single { it.text("Windows") && it.config.getOrNull(SemanticsActions.OnClick) != null }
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
                listOf("Arrow left", "Arrow down", "Arrow up", "Arrow right").forEach { name ->
                    val bounds = key(name).boundsInRoot
                    assertTrue(bounds.width >= 48f && bounds.height >= 48f, "$name must have a full touch target")
                    assertTrue(bounds.left >= 0f && bounds.right <= width && bounds.bottom <= height)
                }
                key("Ctrl").config[SemanticsActions.OnClick].action!!.invoke()
                scene.draw("keyboard-ctrl-$width")
                key("Super").config[SemanticsActions.OnClick].action!!.invoke()
                scene.draw("keyboard-chord-$width")
                key("Arrow right").config[SemanticsActions.OnClick].action!!.invoke()
                scene.draw("keyboard-sent-$width")
                assertEquals(RemoteKeySelection(setOf(RemoteModifier.Ctrl, RemoteModifier.Super)).chord(0x27), sent.single())
                assertFalse(key("Ctrl").config[SemanticsProperties.Selected])
                key("Enter").config[SemanticsActions.OnClick].action!!.invoke()
                assertEquals(streamKeyChord(0x0D), sent.last(), "Enter is never the draft submission")
                key("Alt").config[SemanticsActions.OnClick].action!!.invoke()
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
                assertFalse(key("Alt").config[SemanticsProperties.Selected])
                assertEquals(2, sent.size, "Local state and target changes must not send input")
            } finally {
                scene.close()
            }
        }
    }
}
