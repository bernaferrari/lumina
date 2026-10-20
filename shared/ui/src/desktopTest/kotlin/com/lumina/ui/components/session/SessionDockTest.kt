package com.lumina.ui.components.session

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.lumina.domain.model.RemotePointerMode
import com.lumina.ui.components.LuminaSessionFloatingToolbar
import com.lumina.ui.res.Res
import com.lumina.ui.res.common_chat
import com.lumina.ui.res.common_disconnect
import com.lumina.ui.res.common_screenshot
import com.lumina.ui.res.common_unavailable
import com.lumina.ui.res.common_view_only
import com.lumina.ui.res.sui_send_file
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class SessionDockTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun SemanticsNode.hasText(label: String): Boolean = descendants(this).any {
        it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true
    }
    private fun ImageComposeScene.action(label: String) = nodes().first {
        it.config.getOrNull(SemanticsActions.OnClick) != null && it.hasText(label)
    }
    private fun ImageComposeScene.settle() {
        repeat(3) {
            Snapshot.sendApplyNotifications()
            render(System.nanoTime() + it * 300_000_000L)
        }
    }
    private fun scene(events: MutableList<String>, scale: Float = 1f) = ImageComposeScene(390, 844, Density(1f, scale)) {
        LuminaTheme(darkTheme = true) {
            LuminaSessionFloatingToolbar(
                onDisconnect = { events += "Disconnect" },
                onCycleDisplay = {}, onToggleViewport = {},
                onClipboard = { events += "Paste" }, onRemoteFinder = {},
                onFileTransfer = { events += "Send file" },
                clipboardEnabled = false, clipboardDisabledReason = "Clipboard access is not allowed.",
                onToggleCollab = {}, onToggleAudio = {}, onToggleWatchOnly = { events += "View only" },
                onTogglePointerMode = {}, pointerMode = RemotePointerMode.TRACKPAD,
                collaborationSupported = true, collaborationEnabled = false,
                audioEnabled = false, watchOnlyMode = false, viewportBarVisible = false,
                keyboardSupported = true, onToggleKeyboard = {},
                onChat = { events += "Chat" }, onScreenshot = { events += "Screenshot" },
            )
        }
    }

    @Test fun morePreservesFormerPrimaryActionsAndDispatchesExactlyOnce() {
        val events = mutableListOf<String>()
        val scene = scene(events)
        try {
            scene.settle()
            for (label in listOf(
                l10n(Res.string.common_disconnect),
                l10n(Res.string.common_view_only),
                l10n(Res.string.common_chat),
                l10n(Res.string.common_screenshot),
                l10n(Res.string.sui_send_file),
            )) {
                scene.action("More").config[SemanticsActions.OnClick].action!!.invoke()
                scene.settle()
                scene.action(label).config[SemanticsActions.OnClick].action!!.invoke()
                scene.settle()
                assertEquals(label, events.last())
            }
            assertEquals(5, events.size)
        } finally {
            scene.close()
        }
    }

    @Test fun blockedPasteExplainsPermissionAndDockFitsLargeText() {
        val events = mutableListOf<String>()
        val scene = scene(events, scale = 1.5f)
        try {
            scene.settle()
            val paste = scene.action("Paste")
            assertNotNull(paste.config.getOrNull(SemanticsProperties.Disabled))
            assertEquals(
                l10n(Res.string.common_unavailable, "Clipboard access is not allowed."),
                paste.config.getOrNull(SemanticsProperties.StateDescription),
            )
            for (label in listOf(RemotePointerMode.TRACKPAD.label, "Keyboard", "Paste", "More")) {
                val bounds = scene.action(label).boundsInRoot
                assertTrue(bounds.left >= 0f && bounds.right <= 390f, "$label exceeds the phone width: $bounds")
                assertTrue(bounds.height >= 48f, "$label needs a full touch target")
            }
            assertTrue(events.isEmpty())
            System.getenv("LUMINA_ONBOARDING_SCREENSHOTS")?.let { directory ->
                File(directory, "session-dock-390-large-text.png").apply {
                    parentFile.mkdirs()
                    writeBytes(scene.render(System.nanoTime()).encodeToData()!!.bytes)
                }
            }
        } finally {
            scene.close()
        }
    }
}
