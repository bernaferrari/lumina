package com.lumina.ui.components.session

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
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
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.DesktopCompanionWindow
import com.lumina.engine.protocol.DesktopCompanionWorkspace
import com.lumina.ui.res.Res
import com.lumina.ui.res.menu_open_item
import com.lumina.ui.res.session_move_here
import com.lumina.ui.res.session_workspace
import com.lumina.ui.res.sui_arrange_release_to_move
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.theme.omarchyWebsiteTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A master-and-stack desktop: three tiles on workspace 1, a browser on 2, nothing on 3. */
internal fun arrangeFixture() = DesktopCompanionSnapshot(
    1,
    true,
    videoEnabled = false,
    generation = 1,
    revision = 1,
    workspaces = listOf(
        DesktopCompanionWorkspace(1, "Code", true, 3),
        DesktopCompanionWorkspace(2, "Web", false, 1),
        DesktopCompanionWorkspace(3, "Chat", false, 0),
    ),
    capabilities = listOf(COMPANION_MOVE_WINDOW_CAPABILITY, COMPANION_REORDER_WINDOW_CAPABILITY, COMPANION_WINDOW_STATE_CAPABILITY),
    windows = listOf(
        DesktopCompanionWindow("0xa", "camera.rs", "Neovim", 1, true, 0, 0, 1280, 1440),
        DesktopCompanionWindow("0xb", "Project terminal", "Ghostty", 1, false, 1280, 0, 1280, 720),
        DesktopCompanionWindow("0xc", "Today", "Notes", 1, false, 1280, 720, 1280, 720),
        DesktopCompanionWindow("0xd", "Omarchy — Documentation", "Chromium", 2, true, 0, 0, 2560, 1440),
    ),
)

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class WindowArrangeTest {
    private val all = WindowArrangeAbilities(move = true, reorder = true, windowState = true)
    private fun groups(snapshot: DesktopCompanionSnapshot = arrangeFixture()) =
        arrangedWindowGroups(windowPickerGroups(snapshot, stableWindowOrder(emptyList(), snapshot.windows), ""), null)

    @Test fun pointerResolvesToSwapHalvesOrAnotherWorkspace() {
        val snapshot = arrangeFixture()
        val regions = listOf(
            WindowArrangeRegion(1, null, Rect(0f, 0f, 300f, 40f)),
            WindowArrangeRegion(1, "0xa", Rect(0f, 40f, 300f, 100f)),
            WindowArrangeRegion(1, "0xb", Rect(0f, 100f, 300f, 160f)),
            WindowArrangeRegion(2, null, Rect(0f, 180f, 300f, 220f)),
            WindowArrangeRegion(2, "0xd", Rect(0f, 220f, 300f, 280f)),
        )
        assertEquals(
            WindowDropTarget.Swap("0xb", CompanionWindowReorderPlacement.BEFORE),
            resolveWindowDropTarget(snapshot, all, "0xa", Offset(10f, 110f), regions),
        )
        assertEquals(
            WindowDropTarget.Swap("0xb", CompanionWindowReorderPlacement.AFTER),
            resolveWindowDropTarget(snapshot, all, "0xa", Offset(10f, 150f), regions),
        )
        assertEquals(WindowDropTarget.Move(2), resolveWindowDropTarget(snapshot, all, "0xa", Offset(10f, 250f), regions))
        assertNull(resolveWindowDropTarget(snapshot, all, "0xa", Offset(10f, 60f), regions), "Its own row is no target")
        assertNull(resolveWindowDropTarget(snapshot, all, "0xa", Offset(10f, 400f), regions), "Outside every workspace cancels")
        assertNull(
            resolveWindowDropTarget(snapshot, all.copy(reorder = false), "0xa", Offset(10f, 110f), regions),
            "No swap without the host’s reorder capability",
        )
        assertEquals(
            WindowDropTarget.Move(1),
            resolveWindowDropTarget(snapshot, all, "0xd", Offset(10f, 110f), regions),
            "A window from another workspace moves into this one rather than swapping",
        )
        assertEquals(WindowDropTarget.Move(2), resolveWindowDropTarget(snapshot, all, "0xa", Offset(10f, 219f), regions))
    }

    @Test fun arrowsWalkTheTilingThenTheWorkspacesAndComeBackToNothing() {
        val snapshot = arrangeFixture()
        val groups = groups(snapshot)
        fun step(from: WindowDropTarget?, direction: WindowArrangeStep) =
            stepWindowDropTarget(snapshot, all, groups, "0xa", from, direction)
        val once = step(null, WindowArrangeStep.Down)
        assertEquals(WindowDropTarget.Swap("0xb", CompanionWindowReorderPlacement.AFTER), once)
        val twice = step(once, WindowArrangeStep.Down)
        assertEquals(WindowDropTarget.Swap("0xc", CompanionWindowReorderPlacement.AFTER), twice)
        assertEquals(twice, step(twice, WindowArrangeStep.Down), "The last slot holds")
        assertNull(step(step(twice, WindowArrangeStep.Up), WindowArrangeStep.Up), "Back home means no change")
        val right = step(null, WindowArrangeStep.Right)
        assertEquals(WindowDropTarget.Move(2), right)
        assertEquals(WindowDropTarget.Move(3), step(right, WindowArrangeStep.Right))
        assertNull(step(right, WindowArrangeStep.Left))
    }

    @Test fun pendingArrangementsShowImmediatelyAndClearOnceReflected() {
        val snapshot = arrangeFixture()
        val move = PendingWindowArrangement("0xb", WindowDropTarget.Move(3), 1280, 0)
        val moved = arrangedWindowGroups(windowPickerGroups(snapshot, stableWindowOrder(emptyList(), snapshot.windows), ""), move)
        assertEquals(listOf("0xb"), moved.single { it.workspaceId == 3 }.windows.map { it.address })
        assertEquals(listOf("0xa", "0xc"), moved.single { it.workspaceId == 1 }.windows.map { it.address })
        assertTrue(!move.isReflectedIn(snapshot))
        assertTrue(
            move.isReflectedIn(
                snapshot.copy(
                    windows = snapshot.windows.map {
                        if (it.address ==
                            "0xb"
                        ) {
                            it.copy(workspaceId = 3)
                        } else {
                            it
                        }
                    },
                ),
            ),
        )

        val swap = PendingWindowArrangement("0xc", WindowDropTarget.Swap("0xb", CompanionWindowReorderPlacement.BEFORE), 1280, 720)
        val swapped = arrangedWindowGroups(windowPickerGroups(snapshot, stableWindowOrder(emptyList(), snapshot.windows), ""), swap)
        assertEquals(listOf("0xa", "0xc", "0xb"), swapped.single { it.workspaceId == 1 }.windows.map { it.address })
    }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun ImageComposeScene.named(prefix: String) =
        nodes().first { it.config.getOrNull(SemanticsProperties.ContentDescription)?.any { d -> d.startsWith(prefix) } == true }
    private fun ImageComposeScene.texts() = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }
    private var clock = 0L
    private fun ImageComposeScene.frame() {
        Snapshot.sendApplyNotifications()
        clock += 16_000_000L
        render(clock)
    }

    /** Renders after animations settle. */
    private fun ImageComposeScene.shot(name: String) {
        repeat(40) { frame() }
        val image = render(clock)
        File("build/outputs/window-arrange/$name.png").apply {
            parentFile.mkdirs()
            writeBytes(image.encodeToData()!!.bytes)
        }
    }
    private fun ImageComposeScene.key(key: Key) {
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
        frame()
    }

    private fun panel(
        snapshot: () -> DesktopCompanionSnapshot,
        actions: MutableList<DesktopCompanionAction>,
        width: Int = 320,
        height: Int = 820,
    ) = ImageComposeScene(width, height, Density(1f)) {
        LuminaTheme(colorSchemeOverride = omarchyWebsiteTheme("omarchy:tokyo-night")!!.colorScheme()) {
            Box(Modifier.fillMaxSize()) {
                CompanionWindowPicker(snapshot(), true, actions::add, onClose = {}, compact = true)
            }
        }
    }

    @Test fun draggingARowOntoAnotherWorkspaceMovesItAndTheListFollowsAtOnce() {
        var snapshot by mutableStateOf(arrangeFixture())
        val actions = mutableListOf<DesktopCompanionAction>()
        val scene = panel({ snapshot }, actions)
        try {
            scene.shot("panel")
            val row = scene.named(l10n(Res.string.menu_open_item, "Project terminal")).boundsInRoot
            val web = scene.named(l10n(Res.string.session_workspace, "2, Web")).boundsInRoot
            fun pointer(type: PointerEventType, at: Offset) {
                scene.sendPointerEvent(type, at, type = PointerType.Mouse)
                scene.frame()
            }
            pointer(PointerEventType.Press, row.center)
            for (step in 1..12) pointer(PointerEventType.Move, row.center + (web.center - row.center) * (step / 12f))
            scene.shot("drag-over-workspace")
            assertTrue(
                l10n(Res.string.sui_arrange_release_to_move, "2 · Web") in scene.texts(),
                "The status line says what release will do",
            )
            assertTrue(l10n(Res.string.session_move_here) in scene.texts(), "The target workspace says it will take the window")
            pointer(PointerEventType.Release, web.center)
            scene.shot("drag-released-pending")
            assertEquals("0xb@2", actions.single().target)
            assertEquals(COMPANION_MOVE_WINDOW_CAPABILITY, actions.single().type)
            assertEquals(1L, actions.single().generation)
            val movedRow = scene.named(l10n(Res.string.menu_open_item, "Project terminal")).boundsInRoot
            assertTrue(movedRow.top > web.top, "The row is shown under its new workspace before the host answers")

            snapshot =
                snapshot.copy(revision = 2, windows = snapshot.windows.map { if (it.address == "0xb") it.copy(workspaceId = 2) else it })
            scene.shot("drag-confirmed")
            assertTrue("Waiting for the computer…" !in scene.texts())
        } finally {
            scene.close()
        }
    }

    @Test fun releasingOutsideATargetSendsNothing() {
        val actions = mutableListOf<DesktopCompanionAction>()
        val scene = panel({ arrangeFixture() }, actions)
        try {
            scene.frame()
            val row = scene.named(l10n(Res.string.menu_open_item, "Today")).boundsInRoot
            scene.sendPointerEvent(PointerEventType.Press, row.center, type = PointerType.Mouse)
            scene.sendPointerEvent(PointerEventType.Move, row.center + Offset(0f, 40f), type = PointerType.Mouse)
            scene.sendPointerEvent(PointerEventType.Move, Offset(row.center.x, 810f), type = PointerType.Mouse)
            scene.frame()
            scene.sendPointerEvent(PointerEventType.Release, Offset(row.center.x, 810f), type = PointerType.Mouse)
            scene.frame()
            assertTrue(actions.isEmpty(), "No target, no host change")
        } finally {
            scene.close()
        }
    }

    @Test fun keyboardLiftsChoosesAndDropsAndNumbersSendStraightToAWorkspace() {
        val actions = mutableListOf<DesktopCompanionAction>()
        val scene = panel({ arrangeFixture() }, actions)
        try {
            scene.frame()
            scene.named(l10n(Res.string.menu_open_item, "camera.rs")).config[SemanticsActions.RequestFocus].action!!.invoke()
            scene.frame()
            scene.shot("keyboard-focused")
            scene.key(Key.Spacebar)
            scene.key(Key.DirectionDown)
            scene.shot("keyboard-lifted")
            assertTrue(scene.texts().any { it.startsWith("Press Enter to place it after Project terminal") })
            scene.key(Key.Enter)
            assertEquals("0xa@0xb@after", actions.single().target)
            assertEquals(COMPANION_REORDER_WINDOW_CAPABILITY, actions.single().type)

            scene.named(l10n(Res.string.menu_open_item, "Today")).config[SemanticsActions.RequestFocus].action!!.invoke()
            scene.frame()
            scene.key(Key.Three)
            assertEquals("0xc@3", actions.last().target)
            scene.key(Key.Escape)
            assertEquals(2, actions.size)
        } finally {
            scene.close()
        }
    }
}
