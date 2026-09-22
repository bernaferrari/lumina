package com.luminaflex.ui.platform

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.luminaflex.ui.theme.LuminaTheme
import com.luminaflex.ui.theme.omarchyWebsiteThemes
import java.io.File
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
            var nodes = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
            fun text(node: SemanticsNode) = descendants(node).flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.joinToString { it.text }
            assertFalse(nodes.any { text(it).contains("Connection code") })
            assertFalse(nodes.any { text(it).contains("Relay address") })
            val start = nodes.first { it.config.getOrNull(SemanticsActions.OnClick) != null && text(it) == "Start sharing" }
            assertTrue(start.boundsInRoot.bottom <= 760f)
            val initialActionBounds = start.boundsInRoot
            start.config[SemanticsActions.OnClick].action!!.invoke()
            assertEquals(1, startCount)
            nodes.first { it.config.getOrNull(SemanticsActions.OnClick) != null && text(it) == "Connection options" }
                .config[SemanticsActions.OnClick].action!!.invoke()
            Snapshot.sendApplyNotifications()
            scene.render(System.nanoTime())
            nodes = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
            val expandedStart = nodes.first { it.config.getOrNull(SemanticsActions.OnClick) != null && text(it) == "Start sharing" }
            assertEquals(initialActionBounds, expandedStart.boundsInRoot, "Expanding options must not move the primary action")
            val toggle = nodes.first { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Findable on local network") == true && it.config.getOrNull(SemanticsActions.OnClick) != null }
            assertTrue(toggle.boundsInRoot.width > 400f, "The whole visibility row must be clickable")
            toggle.config[SemanticsActions.OnClick].action!!.invoke()
            assertEquals(false, nearbyValue)
        } finally {
            scene.close()
        }
    }

    @Test
    fun gruvboxSharingControlsRemainReachableAtAdaptiveSizes() {
        for ((width, height) in listOf(390 to 700, 1100 to 800, 844 to 390)) {
            for (running in listOf(false, true)) {
                var actionCount = 0
                val scene = ImageComposeScene(width, height) {
                    LuminaTheme(colorSchemeOverride = omarchyWebsiteThemes.single { it.id == "gruvbox" }.colorScheme()) {
                        DesktopSharingPanel(
                            running = running, nearbyEnabled = true,
                            nearbyStatus = if (running) "Discoverable on your network" else "Visible when sharing starts",
                            tailscaleStatus = "100.74.12.5", tailscaleAddress = "100.74.12.5",
                            connectionCode = null, relayStatus = null, busy = false, error = null, permissionNote = null,
                            accessNote = "Being visible doesn’t grant access. Pair a device to let it connect.",
                            continuesInBackground = true, onPairDevice = {}, onDismiss = {}, onNearbyChange = {},
                            onCopyAddress = {}, onCopyCode = {}, onStartStop = { actionCount++ },
                        )
                    }
                }
                try {
                    Snapshot.sendApplyNotifications()
                    scene.render(System.nanoTime())
                    var nodes = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
                    val label = if (running) "Stop sharing" else "Start sharing"
                    val button = nodes.first { node ->
                        node.config.getOrNull(SemanticsActions.OnClick) != null && descendants(node).any {
                            it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true
                        }
                    }
                    assertTrue(button.boundsInRoot.top >= 0 && button.boundsInRoot.bottom <= height,
                        "Primary action must stay visible at $width x $height")
                    button.config[SemanticsActions.OnClick].action!!.invoke()
                    assertEquals(1, actionCount)
                    System.getenv("LUMINA_ONBOARDING_SCREENSHOTS")?.let { path ->
                        File(path).mkdirs()
                        File(path, "gruvbox-sharing-$width-$height-$running.png")
                            .writeBytes(scene.render(System.nanoTime()).encodeToData()!!.bytes)
                    }
                    assertFalse(nodes.any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Findable on local network") == true })
                    if (!running) assertFalse(nodes.any { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Copy address" } == true })
                    nodes.first { node -> node.config.getOrNull(SemanticsActions.OnClick) != null && descendants(node).any {
                        it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Connection options" } == true
                    } }.config[SemanticsActions.OnClick].action!!.invoke()
                    Snapshot.sendApplyNotifications()
                    scene.render(System.nanoTime())
                    nodes = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
                    val toggle = nodes.first { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Findable on local network") == true }
                    assertEquals(running, toggle.config.contains(SemanticsProperties.Disabled))
                    val expandedButton = nodes.first { node -> node.config.getOrNull(SemanticsActions.OnClick) != null && descendants(node).any {
                        it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true
                    } }
                    assertEquals(button.boundsInRoot, expandedButton.boundsInRoot)
                    System.getenv("LUMINA_ONBOARDING_SCREENSHOTS")?.let { path ->
                        File(path, "gruvbox-sharing-options-$width-$height-$running.png")
                            .writeBytes(scene.render(System.nanoTime()).encodeToData()!!.bytes)
                    }
                } finally { scene.close() }
            }
        }
    }
}
