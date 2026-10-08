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
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.DesktopCompanionWindow
import com.lumina.engine.protocol.DesktopCompanionWorkspace
import com.lumina.ui.platform.desktopTouchPreview
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** On a phone, workspaces are a row of thumb-sized buttons in the bottom controls. */
@OptIn(ExperimentalComposeUiApi::class)
class PhoneWorkspaceStripTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    @Test fun phoneControlsSwitchWorkspacesInOneTap() {
        val snapshot = DesktopCompanionSnapshot(
            schema = 1,
            supported = true,
            videoEnabled = true,
            workspaces = (1..4).map { DesktopCompanionWorkspace(it, it.toString(), active = it == 1, windows = 1) },
            windows = listOf(DesktopCompanionWindow("0x1", "nvim", "nvim", 1, focused = true)),
            capabilities = listOf("remote_navigation"),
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
            val nodes = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
            val cell = nodes.single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Workspace 3") == true &&
                    it.config.getOrNull(SemanticsActions.OnClick) != null
            }
            assertTrue(cell.boundsInRoot.height >= 44f && cell.boundsInRoot.width >= 44f, "A thumb-sized target")
            assertTrue(cell.boundsInRoot.top > 844 / 2, "Within thumb reach, in the bottom controls")
            cell.config[SemanticsActions.OnClick].action!!.invoke()
            assertEquals("3", actions.single().target)
        } finally {
            scene.close()
            desktopTouchPreview = false
        }
    }
}
