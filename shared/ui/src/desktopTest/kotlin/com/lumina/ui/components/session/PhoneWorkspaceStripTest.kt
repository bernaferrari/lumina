package com.lumina.ui.components.session

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionMenuItem
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.DesktopCompanionWindow
import com.lumina.engine.protocol.DesktopCompanionWorkspace
import com.lumina.ui.platform.desktopTouchPreview
import com.lumina.ui.res.Res
import com.lumina.ui.res.session_omarchy_menu
import com.lumina.ui.res.session_workspace
import com.lumina.ui.res.sui_workspace_of
import com.lumina.ui.res.ui_menu_57f5f5
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** On a phone, workspaces are a row of thumb-sized buttons in the session header. */
@OptIn(ExperimentalComposeUiApi::class)
class PhoneWorkspaceStripTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    @Test fun phoneWorkspaceSwitcherExpandsAndSelectsWithoutRemoteMouseInput() {
        val snapshot = DesktopCompanionSnapshot(
            schema = 1,
            supported = true,
            videoEnabled = true,
            workspaces = (1..4).map { DesktopCompanionWorkspace(it, it.toString(), active = it == 1, windows = 1) },
            windows = listOf(DesktopCompanionWindow("0x1", "nvim", "nvim", 1, focused = true)),
            capabilities = listOf("remote_navigation"),
            menu = listOf(DesktopCompanionMenuItem("style", label = "Style")),
        )
        val actions = mutableListOf<DesktopCompanionAction>()
        desktopTouchPreview = true
        val scene = ImageComposeScene(390, 844, Density(1f)) {
            LuminaTheme {
                SessionControlDeck(
                    visible = true, snapshot = snapshot, loading = false, errorMessage = null, watchOnly = false,
                    onRefresh = {}, onDismiss = {}, onDisconnect = {}, onInvokeAction = { actions += it },
                    fullScreen = true, sessionInputAvailable = true, videoSurface = {},
                )
            }
        }
        try {
            repeat(10) {
                Snapshot.sendApplyNotifications()
                scene.render(it * 50_000_000L)
            }
            val folded = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }.single {
                it.config.getOrNull(
                    SemanticsProperties.ContentDescription,
                )?.contains(l10n(Res.string.sui_workspace_of, "1", "4")) == true &&
                    it.config.getOrNull(SemanticsActions.OnClick) != null
            }
            folded.config[SemanticsActions.OnClick].action!!.invoke()
            repeat(10) {
                Snapshot.sendApplyNotifications()
                scene.render((10 + it) * 50_000_000L)
            }
            val nodes = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
            val cell = nodes.single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.session_workspace, "3")) == true &&
                    it.config.getOrNull(SemanticsActions.OnClick) != null
            }
            assertTrue(cell.boundsInRoot.height >= 44f && cell.boundsInRoot.width >= 44f, "A thumb-sized target")
            assertTrue(cell.boundsInRoot.top < 844 / 2, "Workspace controls belong to the shared session header")
            cell.config[SemanticsActions.OnClick].action!!.invoke()
            assertEquals("3", actions.single().target)

            // The Waybar-style launcher leads the row and opens the Omarchy menu in Tools.
            val menu = nodes.single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.session_omarchy_menu)) ==
                    true
            }
            assertTrue(menu.boundsInRoot.right <= cell.boundsInRoot.left, "The menu leads the workspaces, as on Waybar")
            menu.config[SemanticsActions.OnClick].action!!.invoke()
            repeat(10) {
                Snapshot.sendApplyNotifications()
                scene.render((20 + it) * 50_000_000L)
            }
            val tab = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }.single {
                it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == l10n(Res.string.ui_menu_57f5f5) } == true &&
                    it.config.getOrNull(SemanticsActions.OnClick) != null
            }
            assertEquals(true, tab.config.getOrNull(SemanticsProperties.Selected))
        } finally {
            scene.close()
            desktopTouchPreview = false
        }
    }
}
