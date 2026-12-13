package com.lumina.ui.platform

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import com.lumina.ui.res.Res
import com.lumina.ui.res.platform_copy_invitation
import com.lumina.ui.res.platform_pair_a_device
import com.lumina.ui.res.ux_path_tailscale
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** "Pair a device" swaps the sharing panel for the pairing dialog without breaking composition. */
@OptIn(ExperimentalComposeUiApi::class)
class SharingToPairingTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    @Test
    fun clipboardGetsOneLinkAndTemporaryFilesAreRemovedEvenAfterFailure() = runBlocking {
        lateinit var directory: File
        val uri = "lumina://pair?n=Studio%20PC"
        val link = pairingClipboardText {
            directory = it.parentFile
            it.writeText("$uri\r\n")
        }
        assertEquals(uri, link)
        assertFalse(directory.exists())
        assertEquals(null, pairingClipboardText { it.writeText("\n") })
        assertFailsWith<IllegalStateException> {
            pairingClipboardText {
                directory = it.parentFile
                it.writeText("partial")
                error("export failed")
            }
        }
        assertFalse(directory.exists())
    }

    @Test
    fun lateTailscaleResultsUpdateOnlyAnUntouchedEndpoint() {
        var ip by mutableStateOf<String?>(null)
        var port by mutableStateOf(4433)
        val scene = ImageComposeScene(1100, 800, Density(1f)) {
            LuminaTheme {
                DesktopPairingDialog(ip, port, checkingTailscale = ip == null, onDismiss = {})
            }
        }
        try {
            fun draw() {
                repeat(3) {
                    Snapshot.sendApplyNotifications()
                    scene.render(System.nanoTime())
                }
            }
            fun nodes() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
            fun field() = nodes().first { it.config.getOrNull(SemanticsActions.SetText) != null }
            fun address() = field().config[SemanticsProperties.EditableText].text
            draw()
            assertEquals("", address())
            ip = "100.74.12.5"
            draw()
            assertEquals("100.74.12.5:4433", address())
            assertTrue(nodes().any { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == l10n(Res.string.ux_path_tailscale) } == true
            })
            ip = "fd7a:115c:a1e0::1"
            port = 5443
            draw()
            assertEquals("[fd7a:115c:a1e0::1]:5443", address())
            field().config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("studio.ts.net:4433"))
            draw()
            ip = "100.74.12.6"
            draw()
            assertEquals("studio.ts.net:4433", address())
            field().config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(""))
            draw()
            ip = "100.74.12.7"
            draw()
            assertEquals("", address())
        } finally {
            scene.close()
        }
    }

    @Test fun pairADeviceOpensThePairingDialog() {
        var showPairing by mutableStateOf(false)
        var running by mutableStateOf(false)
        val errors = mutableListOf<Throwable>()
        val scene = ImageComposeScene(1100, 800, Density(1f)) {
            LuminaTheme {
                if (showPairing) {
                    DesktopPairingDialog("100.74.12.5", 4433, onDismiss = { showPairing = false })
                } else {
                    DesktopSharingPanel(
                        running = running, nearbyEnabled = true,
                        tailscaleAddress = "100.74.12.5", connectionCode = null,
                        busy = false, error = null,
                        onPairDevice = {
                            // The overlay starts sharing first, then shows pairing.
                            running = true
                            showPairing = true
                        },
                        onDismiss = {}, onNearbyChange = {}, onCopyAddress = {}, onCopyCode = {}, onStartStop = {},
                    )
                }
            }
        }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> errors += e }
        try {
            fun draw() {
                Snapshot.sendApplyNotifications()
                scene.render(System.nanoTime())
            }
            fun nodes() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
            draw()
            nodes().first { node ->
                node.config.getOrNull(SemanticsActions.OnClick) != null &&
                    descendants(node).any {
                        it.config.getOrNull(SemanticsProperties.Text)?.any { t ->
                            t.text ==
                                l10n(Res.string.platform_pair_a_device)
                        } ==
                            true
                    }
            }.config[SemanticsActions.OnClick].action!!.invoke()
            repeat(5) { draw() }
            val texts = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }
            assertTrue(errors.isEmpty(), "No composition errors: $errors")
            assertTrue(l10n(Res.string.platform_copy_invitation) in texts, "The pairing dialog is shown: $texts")
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
            scene.close()
        }
    }
}
