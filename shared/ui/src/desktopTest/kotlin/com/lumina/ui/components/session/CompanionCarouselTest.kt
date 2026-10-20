package com.lumina.ui.components.session

import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import com.lumina.engine.protocol.*
import com.lumina.ui.res.Res
import com.lumina.ui.res.session_choose_a_window
import com.lumina.ui.res.ui_next_window_in_this_workspace_ba7330
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
class CompanionCarouselTest {
    private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)

    @Test fun confirmedWindowTitleAndExactNeighborDoNotEchoHostUpdates() {
        var snapshot by mutableStateOf(
            DesktopCompanionSnapshot(
                schema = 1,
                supported = true,
                videoEnabled = true,
                windows = listOf(
                    DesktopCompanionWindow("a", "Left", "Terminal", 1, true, x = 0, y = 0, width = 800, height = 600),
                    DesktopCompanionWindow("b", "Right", "Browser", 1, false, x = 800, y = 0, width = 800, height = 600),
                ),
                workspaceViewport = DesktopCompanionViewport(0, 0, 1600, 600),
                shortcuts = listOf(DesktopCompanionShortcut("semantic:focus_right", "Focus right", "")),
            ),
        )
        val actions = mutableListOf<DesktopCompanionAction>()
        val scene = ImageComposeScene(390, 76, Density(1f)) {
            LuminaTheme(darkTheme = true) { CompanionWindowCarousel(snapshot, true, actions::add) }
        }
        var frame = 0L
        fun settle() {
            repeat(45) {
                Snapshot.sendApplyNotifications()
                scene.render(++frame * 16_666_667L)
            }
        }
        fun all() = scene.semanticsOwners.flatMap { nodes(it.rootSemanticsNode) }
        try {
            settle()
            fun focusedTile() = all().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.session_choose_a_window)) ==
                    true
            }
            assertEquals(195f, focusedTile().boundsInRoot.center.x, 1f, "Focus stays centered even when two windows share the monitor")
            snapshot = snapshot.copy(workspaceViewport = DesktopCompanionViewport(400, 0, 1200, 600))
            settle()
            assertEquals(195f, focusedTile().boundsInRoot.center.x, 1f, "Viewport movement must not retarget the carousel")
            focusedTile().config[SemanticsActions.OnClick].action!!.invoke()
            settle()
            assertTrue(actions.isEmpty(), "Tapping the focused app must not resend focus")
            val arrow = all().single {
                it.config.getOrNull(
                    SemanticsProperties.ContentDescription,
                )?.contains(l10n(Res.string.ui_next_window_in_this_workspace_ba7330)) ==
                    true
            }
            arrow.config[SemanticsActions.OnClick].action!!.invoke()
            assertEquals(listOf(DesktopCompanionAction("focus_window", "b")), actions)
            snapshot = snapshot.copy(windows = snapshot.windows.map { it.copy(focused = it.address == "b") })
            settle()
            val tile = focusedTile()
            assertTrue(tile.boundsInRoot.width > 200f, "The title needs room to be readable")
            assertTrue(tile.boundsInRoot.height >= 48f)
            assertEquals(195f, tile.boundsInRoot.center.x, 1f)
            assertEquals(1, actions.size, "Host focus synchronization must not send a second focus action")
        } finally {
            scene.close()
        }
    }
}
