package com.lumina.ui.components.session

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.scene.ComposeScenePointer
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionMenuItem
import com.lumina.engine.protocol.DesktopCompanionShortcut
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.DesktopCompanionWindow
import com.lumina.engine.protocol.DesktopCompanionWorkspace
import com.lumina.ui.res.Res
import com.lumina.ui.res.default_workspace_layout
import com.lumina.ui.res.desktop_workspace_layout
import com.lumina.ui.res.menu_default_agent_item
import com.lumina.ui.res.menu_install_app
import com.lumina.ui.res.session_back_to_the_computer_s_screen
import com.lumina.ui.res.sui_palette_screen_on_title
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The Hyprland session: palette search, workspace stepping, and the three-finger swipe. */
@OptIn(ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
class HyprlandSessionTest {
    @Test fun exactAppNameRanksBeforeLongerNamesRegardlessOfHostOrder() {
        val bot = DesktopCompanionMenuItem(
            "bot",
            label = "Grok Bot",
            action = DesktopCompanionAction("menu_action", "apps.app.app:491e46a2601055f2b87095310b48e400"),
        )
        val terminal = DesktopCompanionMenuItem(
            "terminal",
            label = "Grok",
            action = DesktopCompanionAction("menu_action", "apps.app.agent:grok"),
        )
        val entries = paletteEntries(snapshot.copy(windows = emptyList(), menu = listOf(bot, terminal)))
        assertEquals(terminal.action, filterPalette(entries, " GROK ").first().action)
        assertEquals(bot.action, filterPalette(entries, "grok bot").first().action)
    }

    @Test fun paletteDistinguishesInstallingFromOpeningTheSameApp() {
        val installer = DesktopCompanionMenuItem(
            "install-grok",
            label = "Grok Bot",
            action = DesktopCompanionAction("menu_action", "install.ai.grok-bot"),
        )
        val launch = DesktopCompanionMenuItem(
            "grok-app",
            label = "Grok Bot",
            action = DesktopCompanionAction("menu_action", "apps.app.app:491e46a2601055f2b87095310b48e400"),
        )
        val entries = paletteEntries(snapshot.copy(windows = emptyList(), menu = listOf(installer, launch)))
        val results = filterPalette(entries, "grok")
        assertEquals(launch.action, results.first().action)
        assertEquals("Grok Bot", results.first().title)
        assertEquals(l10n(Res.string.menu_install_app, "Grok Bot"), results.last().title)
        assertEquals(launch.action, filterPalette(entries, "bot").first().action)
    }

    @Test fun grokTerminalLauncherIsDistinctFromChangingTheDefaultAgent() {
        val choose = DesktopCompanionMenuItem(
            "setup.default.agent.grok",
            parentId = "setup",
            label = "Grok ✓",
            action = DesktopCompanionAction("menu_action", "setup.default.agent.grok"),
        )
        val launch = DesktopCompanionMenuItem(
            "apps.app.agent:grok",
            parentId = "apps",
            label = "Grok",
            description = "Open in terminal",
            action = DesktopCompanionAction("menu_action", "apps.app.agent:grok"),
        )
        val withAgents = snapshot.copy(
            menu = listOf(
                DesktopCompanionMenuItem("setup", label = "Setup"),
                choose,
                DesktopCompanionMenuItem("apps", label = "Apps"),
                launch,
            ),
        )
        val results = filterPalette(paletteEntries(withAgents), "grok")
        assertEquals(launch.action, results.first().action)
        assertEquals("Open in terminal", results.first().detail)
        assertEquals(l10n(Res.string.menu_default_agent_item, "Grok ✓"), results.last().title)
    }

    private val snapshot = DesktopCompanionSnapshot(
        schema = 1,
        supported = true,
        workspaces = listOf(
            DesktopCompanionWorkspace(1, "1", active = false, windows = 2),
            DesktopCompanionWorkspace(2, "code", active = true, windows = 1),
            DesktopCompanionWorkspace(4, "chat", active = false, windows = 1),
        ),
        windows = listOf(
            DesktopCompanionWindow("0x1", "Lumina — Chromium", "chromium", 1, focused = false, x = 0, y = 0, width = 100, height = 100),
            DesktopCompanionWindow("0x2", "main.kt", "nvim", 2, focused = true, x = 0, y = 0, width = 100, height = 100),
            DesktopCompanionWindow("0x3", "Signal", "Signal", 4, focused = false, x = 0, y = 0, width = 100, height = 100),
        ),
        shortcuts = listOf(DesktopCompanionShortcut("semantic:fullscreen", "Fullscreen", "Super + F")),
        keybinds = listOf(
            com.lumina.engine.protocol.DesktopCompanionKeybind(listOf("SUPER"), "RETURN", "terminal"),
            com.lumina.engine.protocol.DesktopCompanionKeybind(listOf("SUPER", "SHIFT"), "code:65", "odd key"),
        ),
        menu = listOf(
            DesktopCompanionMenuItem("style", label = "Style"),
            DesktopCompanionMenuItem("style:theme", "style", "Theme"),
            DesktopCompanionMenuItem("style:theme:nord", "style:theme", "Nord", action = DesktopCompanionAction("theme", "nord")),
        ),
        videoEnabled = false,
    )

    @Test fun paletteFindsWindowsWorkspacesActionsAndShortcuts() {
        val entries = paletteEntries(snapshot)
        assertEquals(DesktopCompanionAction("focus_window", "0x3"), filterPalette(entries, "signal").first().action)
        assertEquals(
            DesktopCompanionAction("workspace", "2"),
            filterPalette(entries, "code").first {
                it.kind == PaletteKind.Workspace
            }.action,
        )
        val nord = filterPalette(entries, "nord").single()
        assertEquals("Style › Theme", nord.detail)
        assertEquals(DesktopCompanionAction("shortcut", "semantic:fullscreen"), filterPalette(entries, "full").single().action)
        assertTrue(filterPalette(entries, "chrom lum").single().title.startsWith("Lumina"), "Every word must match")
        assertEquals(entries, filterPalette(entries, "  "))
    }

    @Test fun keybindsArePressedAsChordsAndReadNaturally() {
        val entries = filterPalette(paletteEntries(snapshot), "terminal")
        val terminal = entries.single()
        assertEquals("Terminal", terminal.title)
        assertEquals("Super + Enter", terminal.detail)
        assertEquals(null, terminal.action)
        val chord = assertNotNull(terminal.chord)
        assertEquals(com.lumina.engine.sunshine.SunshineInputEvent.Key(0x5B, true), chord.first())
        assertEquals(com.lumina.engine.sunshine.SunshineInputEvent.Key(0x0D, true), chord[1])
        assertEquals(com.lumina.engine.sunshine.SunshineInputEvent.Key(0x5B, false), chord.last())
        assertEquals(
            null,
            filterPalette(paletteEntries(snapshot), "odd key").single().chord,
            "Unknown keys are shown, not pressed",
        )
        assertEquals(0x70, hyprlandKeyCode("F1"))
        assertEquals(0x42, hyprlandKeyCode("b"))
        assertEquals(0xAF, hyprlandKeyCode("XF86AudioRaiseVolume"))
    }

    @Test fun mouseModeSearchTargetsTheCurrentWorkspaceAndSeparatesTheHostDefault() {
        val target = "appearance.workspace-layout.floating"
        val hostDefault = DesktopCompanionMenuItem(target, label = "Floating", action = DesktopCompanionAction("menu_action", target))
        val capable = snapshot.copy(
            capabilities = listOf("workspace_layout"),
            workspaces = listOf(DesktopCompanionWorkspace(7, "studio", active = true, windows = 0, layout = "floating")),
            menu = listOf(hostDefault),
        )
        val entries = paletteEntries(capable)
        val floating = filterPalette(entries, "mouse mode").single()
        assertEquals(DesktopCompanionAction("workspace_layout", "7@floating"), floating.action)
        assertTrue(floating.current)
        assertEquals(l10n(Res.string.desktop_workspace_layout, 7), floating.detail)
        assertEquals(l10n(Res.string.default_workspace_layout), entries.single { it.action == hostDefault.action }.detail)
        assertTrue(filterPalette(paletteEntries(capable.copy(capabilities = emptyList())), "mouse mode").isEmpty())
        assertTrue(filterPalette(paletteEntries(capable.copy(workspaces = emptyList())), "mouse mode").isEmpty())
    }

    @Test fun phonePaletteSearchRunsFloatingOnTheFocusedWorkspace() {
        val desktop = snapshot.copy(capabilities = listOf("workspace_layout"), generation = 3, revision = 9)
        val calls = mutableListOf<DesktopCompanionAction>()
        val scene = ImageComposeScene(390, 844, Density(1f)) {
            LuminaTheme { CompanionCommandPalette(desktop, true, calls::add, {}) }
        }
        fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
        fun nodes() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
        fun draw() {
            Snapshot.sendApplyNotifications()
            scene.render().close()
        }
        try {
            draw()
            nodes().first { it.config.getOrNull(SemanticsActions.SetText) != null }
                .config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("mouse mode"))
            draw()
            assertTrue(calls.isEmpty())
            val row = nodes().single { node ->
                node.config.getOrNull(SemanticsProperties.Selected) == true &&
                    node.config.getOrNull(SemanticsActions.OnClick) != null
            }
            row.config[SemanticsActions.OnClick].action!!.invoke()
            assertEquals(listOf(DesktopCompanionAction("workspace_layout", "2@floating").scopedTo(desktop)), calls)
        } finally {
            scene.close()
        }
    }

    @Test fun repeatedBindingsAndIncompleteMenuBranchesStillProduceUniqueUsableResults() {
        val bind = snapshot.keybinds.first()
        val entries = paletteEntries(
            snapshot.copy(
                keybinds = listOf(bind, bind, bind.copy(description = "Launch shell")),
                menu = listOf(
                    DesktopCompanionMenuItem(
                        "orphan",
                        parentId = "missing",
                        label = "Hidden",
                        action = DesktopCompanionAction("menu_action", "orphan"),
                    ),
                ),
            ),
        )
        assertEquals(entries.map { it.key }.distinct().size, entries.size)
        assertEquals(2, entries.count { it.kind == PaletteKind.Keybind })
        assertTrue(filterPalette(entries, "Hidden").isEmpty())
    }

    @Test fun workspaceStepsWrapAroundTheExistingOnes() {
        assertEquals(4, adjacentWorkspace(snapshot, 1))
        assertEquals(1, adjacentWorkspace(snapshot, -1))
        assertEquals(
            1,
            adjacentWorkspace(
                snapshot.copy(
                    workspaces = snapshot.workspaces.map {
                        if (it.id ==
                            4
                        ) {
                            it.copy(active = true)
                        } else {
                            it.copy(active = false)
                        }
                    },
                ),
                1,
            ),
        )
        assertEquals(null, adjacentWorkspace(null, 1))
    }

    private fun swipe(dx: Float, dy: Float = 0f): List<SunshineGestureEvent> {
        val events = mutableListOf<SunshineGestureEvent>()
        val scene = ImageComposeScene(400, 400, Density(1f)) {
            Box(
                Modifier.fillMaxSize().sunshineGestures(
                    SunshinePointerMode.Trackpad,
                    Size(400f, 400f),
                    Size(800f, 400f),
                    SunshineViewportTransform(),
                    onInput = events::add,
                ),
            )
        }
        try {
            Snapshot.sendApplyNotifications()
            scene.render()
            fun fingers(type: PointerEventType, shift: Offset, pressed: Boolean, count: Int, time: Long) {
                val points = (0 until count).map {
                    ComposeScenePointer(PointerId(it.toLong()), Offset(150f + it * 40f, 200f) + shift, pressed, PointerType.Touch)
                }
                scene.sendPointerEvent(eventType = type, pointers = points, timeMillis = time)
                scene.render(time * 1_000_000)
            }
            fingers(PointerEventType.Press, Offset.Zero, true, 1, 100)
            fingers(PointerEventType.Press, Offset.Zero, true, 2, 105)
            fingers(PointerEventType.Press, Offset.Zero, true, 3, 110)
            repeat(6) { fingers(PointerEventType.Move, Offset(dx * (it + 1) / 6f, dy * (it + 1) / 6f), true, 3, 130L + it * 16) }
            fingers(PointerEventType.Release, Offset(dx, dy), false, 3, 300)
        } finally {
            scene.close()
        }
        return events
    }

    @Test fun threeFingerSwipeChangesWorkspaceAndNeverClicks() {
        val left = swipe(-120f)
        assertEquals(
            listOf<SunshineGestureEvent>(SunshineGestureEvent.WorkspaceSwipe(1)),
            left.filterIsInstance<SunshineGestureEvent.WorkspaceSwipe>(),
        )
        assertTrue(left.none { it is SunshineGestureEvent.Button || it is SunshineGestureEvent.Scroll })
        assertEquals(SunshineGestureEvent.WorkspaceSwipe(-1), swipe(120f).filterIsInstance<SunshineGestureEvent.WorkspaceSwipe>().single())
        assertTrue(swipe(20f, 120f).none { it is SunshineGestureEvent.WorkspaceSwipe }, "A vertical swipe is not a workspace change")
    }
}

class DeviceScreenTest {
    @Test fun deviceScreensAreEvenPixelSizesWithQuarterScales() {
        assertEquals("1170x2532@3", clientDisplayTarget(1170, 2532, 3f))
        assertEquals("2560x1600@2", clientDisplayTarget(2560, 1601, 2f))
        assertEquals("1920x1080@1.25", clientDisplayTarget(1920, 1080, 1.3f))
        assertEquals("320x7680@1", clientDisplayTarget(100, 9000, 0.5f))
    }

    @Test fun appModeCarriesTheSizeOnlyWhenTheScreenIsMissing() {
        val base = DesktopCompanionSnapshot(schema = 1, supported = true, videoEnabled = false)
        assertEquals(DesktopCompanionAction("app_mode", "0x1 1170x2532@3"), appModeAction(base, "0x1", "1170x2532@3"))
        val withScreen = base.copy(virtualDisplay = com.lumina.engine.protocol.DesktopCompanionVirtualDisplay("LUMINA-1", 1170, 2532, 300))
        assertEquals(DesktopCompanionAction("app_mode", "0x1"), appModeAction(withScreen, "0x1", "1170x2532@3"))
        assertEquals(
            l10n(Res.string.session_back_to_the_computer_s_screen),
            paletteEntries(withScreen, virtualDisplayLab = true).first().title,
        )
        assertEquals(
            l10n(Res.string.sui_palette_screen_on_title),
            paletteEntries(base, "1170x2532@3", virtualDisplayLab = true).first().title,
        )
    }

    @Test fun virtualOutputEntriesAreHiddenUnlessTheLabFlagIsOn() {
        val base = DesktopCompanionSnapshot(schema = 1, supported = true, videoEnabled = false)
        val withScreen = base.copy(virtualDisplay = com.lumina.engine.protocol.DesktopCompanionVirtualDisplay("LUMINA-1", 1170, 2532, 300))
        // Default off: neither "make" nor "remove" the client screen is offered.
        assertTrue(paletteEntries(base, "1170x2532@3").none { it.key.startsWith("screen:") })
        assertTrue(paletteEntries(withScreen).none { it.key.startsWith("screen:") })
        assertTrue(paletteEntries(withScreen, virtualDisplayLab = true).any { it.key == "screen:off" })
        assertTrue(paletteEntries(base, "1170x2532@3", virtualDisplayLab = true).any { it.key == "screen:on" })
    }
}
