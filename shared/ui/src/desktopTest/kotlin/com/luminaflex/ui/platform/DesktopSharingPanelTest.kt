package com.luminaflex.ui.platform

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.luminaflex.ui.theme.LuminaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class DesktopSharingPanelTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    @Test
    fun localSharingDoesNotRequireRelaySetupAndStartIsActionable() {
        var startCount = 0
        var nearbyValue: Boolean? = null
        val scene = ImageComposeScene(900, 760) {
            LuminaTheme {
                DesktopSharingPanel(
                    running = false, nearbyEnabled = true, nearbyStatus = "Visible when sharing starts",
                    tailscaleStatus = "Not installed", tailscaleAddress = null,
                    connectionCode = null, relayStatus = null, busy = false, error = null, permissionNote = null,
                    accessNote = "A password is required to connect.", onDismiss = {},
                    onNearbyChange = { nearbyValue = it }, onCopyAddress = {}, onCopyCode = {},
                    onStartStop = { startCount++ },
                )
            }
        }
        try {
            Snapshot.sendApplyNotifications()
            scene.render(System.nanoTime())
            val nodes = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
            fun text(node: SemanticsNode) = descendants(node).flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.joinToString { it.text }
            assertFalse(nodes.any { text(it).contains("Connection code") })
            assertFalse(nodes.any { text(it).contains("Relay address") })
            val start = nodes.first { it.config.getOrNull(SemanticsActions.OnClick) != null && text(it) == "Start sharing" }
            assertTrue(start.boundsInRoot.bottom <= 760f)
            start.config[SemanticsActions.OnClick].action!!.invoke()
            assertEquals(1, startCount)
            val toggle = nodes.first { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Nearby devices") == true && it.config.getOrNull(SemanticsActions.OnClick) != null }
            toggle.config[SemanticsActions.OnClick].action!!.invoke()
            assertEquals(false, nearbyValue)
        } finally {
            scene.close()
        }
    }
}
