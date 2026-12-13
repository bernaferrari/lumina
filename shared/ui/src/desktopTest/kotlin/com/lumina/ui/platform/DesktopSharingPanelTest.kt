package com.lumina.ui.platform

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.lumina.ui.res.Res
import com.lumina.ui.res.onb_start_sharing
import com.lumina.ui.res.platform_pair_a_device
import com.lumina.ui.res.platform_visible_nearby
import com.lumina.ui.res.session_diagnostic_codec_unavailable
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.theme.omarchyWebsiteThemes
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
                    running = false, nearbyEnabled = true,
                    tailscaleAddress = null,
                    connectionCode = null, busy = false, error = null,
                    onDismiss = {},
                    onNearbyChange = { nearbyValue = it }, onCopyAddress = {}, onCopyCode = {},
                    onStartStop = { startCount++ },
                )
            }
        }
        try {
            Snapshot.sendApplyNotifications()
            scene.render(System.nanoTime())
            var nodes = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
            fun text(node: SemanticsNode) =
                descendants(node).flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.joinToString { it.text }
            assertFalse(nodes.any { text(it).contains("Connection code") })
            assertFalse(nodes.any { text(it).contains("Relay address") })
            val start = nodes.first {
                it.config.getOrNull(SemanticsActions.OnClick) != null &&
                    text(it) == l10n(Res.string.onb_start_sharing)
            }
            assertTrue(start.boundsInRoot.bottom <= 760f)
            val initialActionBounds = start.boundsInRoot
            start.config[SemanticsActions.OnClick].action!!.invoke()
            assertEquals(1, startCount)
            assertTrue(initialActionBounds.width > 0f)
            val toggle = nodes.first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.platform_visible_nearby)) == true &&
                    it.config.getOrNull(SemanticsActions.OnClick) != null
            }
            assertTrue(toggle.boundsInRoot.width > 380f, "The whole visibility row must be clickable")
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
                            running = running, nearbyEnabled = true, nearbyReady = false,
                            tailscaleAddress = "100.74.12.5",
                            connectionCode = null, busy = false, error = null,
                            fingerprint = "9f2c41aa07be3d11c4e8905f6ad27b3c11e0f4a98d2c7b6e5f1a0c3d9e8b7a6f",
                            onPairDevice = {}, onDismiss = {}, onNearbyChange = {},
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
                        node.config.getOrNull(SemanticsActions.OnClick) != null &&
                            descendants(node).any {
                                it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true
                            }
                    }
                    assertTrue(
                        button.boundsInRoot.top >= 0 && button.boundsInRoot.bottom <= height,
                        "Primary action must stay visible at $width x $height",
                    )
                    button.config[SemanticsActions.OnClick].action!!.invoke()
                    assertEquals(1, actionCount)
                    System.getenv("LUMINA_ONBOARDING_SCREENSHOTS")?.let { path ->
                        File(path).mkdirs()
                        File(path, "gruvbox-sharing-$width-$height-$running.png")
                            .writeBytes(scene.render(System.nanoTime()).encodeToData()!!.bytes)
                    }
                    fun texts() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
                        .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }
                    // Off: one setting and two ways to begin. On: copyable addresses and pairing.
                    assertTrue(texts().contains(l10n(Res.string.platform_visible_nearby)))
                    assertEquals(running, texts().contains("100.74.12.5"), "The address shows only while sharing is on")
                    assertTrue(texts().contains(l10n(Res.string.platform_pair_a_device)))
                    assertTrue(texts().contains(if (running) "100.74.12.5" else "Connected"), "Tailscale is always shown as a status")
                    assertTrue(texts().none { it.length > 70 }, "No sentences to read: ${texts().filter { it.length > 70 }}")
                    if (running) {
                        assertTrue(l10n(Res.string.session_diagnostic_codec_unavailable) in texts())
                        assertFalse(texts().any { it.startsWith("9F2C 41AA") }, "The security code waits behind a link")
                        nodes.first {
                            it.config.getOrNull(SemanticsActions.OnClick) != null &&
                                descendants(it).any { d ->
                                    d.config.getOrNull(SemanticsProperties.Text)?.any { t ->
                                        t.text ==
                                            "Show security code"
                                    } ==
                                        true
                                }
                        }
                            .config[SemanticsActions.OnClick].action!!.invoke()
                        scene.render(System.nanoTime())
                        assertTrue(texts().any { it.startsWith("9F2C 41AA") }, "Shown in the trust prompt’s format")
                    }
                    System.getenv("LUMINA_ONBOARDING_SCREENSHOTS")?.let { path ->
                        File(path, "gruvbox-sharing-options-$width-$height-$running.png")
                            .writeBytes(scene.render(System.nanoTime()).encodeToData()!!.bytes)
                    }
                } finally {
                    scene.close()
                }
            }
        }
    }
}
