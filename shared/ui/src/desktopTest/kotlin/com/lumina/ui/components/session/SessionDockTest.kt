package com.lumina.ui.components.session

import androidx.compose.runtime.mutableStateOf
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
import com.lumina.ui.components.SessionToolbarPlacement
import com.lumina.ui.res.Res
import com.lumina.ui.res.common_chat
import com.lumina.ui.res.common_unavailable
import com.lumina.ui.res.common_view_only
import com.lumina.ui.res.sui_send_file
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class SessionDockTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun SemanticsNode.hasText(label: String): Boolean = descendants(this).any {
        it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true ||
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.any { text -> text == label } == true
    }
    private fun ImageComposeScene.action(label: String) = nodes().first {
        it.config.getOrNull(SemanticsActions.OnClick) != null && it.hasText(label)
    }
    private fun ImageComposeScene.click(label: String) {
        action(label).config[SemanticsActions.OnClick].action!!.invoke()
        settle()
    }
    private fun ImageComposeScene.settle() {
        repeat(3) {
            Snapshot.sendApplyNotifications()
            render(System.nanoTime() + it * 300_000_000L)
        }
    }

    private fun toolbarScene(
        placement: SessionToolbarPlacement,
        events: MutableList<String>,
        watchOnly: androidx.compose.runtime.MutableState<Boolean> = mutableStateOf(false),
    ) = ImageComposeScene(390, 844, Density(1f)) {
        LuminaTheme(darkTheme = true) {
            LuminaSessionFloatingToolbar(
                onDisconnect = { events += "Disconnect" },
                onCycleDisplay = {},
                onToggleViewport = {},
                onClipboard = { events += "Paste" },
                onRemoteFinder = {},
                onFileTransfer = { events += "Send file" },
                clipboardEnabled = false,
                clipboardDisabledReason = "Clipboard access is not allowed.",
                onToggleCollab = {},
                onToggleAudio = {},
                onToggleWatchOnly = {
                    watchOnly.value = !watchOnly.value
                    events += "View only"
                },
                onSelectPointerMode = {},
                pointerMode = RemotePointerMode.TRACKPAD,
                collaborationSupported = true,
                collaborationEnabled = false,
                audioEnabled = false,
                watchOnlyMode = watchOnly.value,
                viewportBarVisible = false,
                keyboardSupported = true,
                onToggleKeyboard = {},
                onChat = { events += "Chat" },
                onScreenshot = { events += "Screenshot" },
                onTunnels = { events += "Tunnels" },
                developerMode = true,
                placement = placement,
                toolbarVisible = true,
                onToggleToolbar = {},
                clipboardInOverflow = placement != SessionToolbarPlacement.MobileMore,
            )
        }
    }

    @Test
    fun mobileMoreViewOnlySwitchTogglesInPlaceWithStableLabel() {
        val events = mutableListOf<String>()
        val watchOnly = mutableStateOf(false)
        val scene = toolbarScene(SessionToolbarPlacement.MobileMore, events, watchOnly)
        try {
            scene.settle()
            val viewOnly = l10n(Res.string.common_view_only)
            scene.click("More")
            scene.click(viewOnly)
            assertTrue(watchOnly.value)
            // The switch stays in the open sheet, so the same stable label can switch back.
            scene.click(viewOnly)
            assertFalse(watchOnly.value)
            scene.click(l10n(Res.string.common_chat))
            assertEquals(listOf("View only", "View only", "Chat"), events)
        } finally {
            scene.close()
        }
    }

    @Test
    fun desktopHeaderKeepsDisabledPasteReasonAndHidesUnsupportedFiles() {
        val events = mutableListOf<String>()
        val scene = ImageComposeScene(640, 120, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                LuminaSessionFloatingToolbar(
                    onDisconnect = {},
                    onCycleDisplay = {},
                    onToggleViewport = {},
                    onClipboard = {},
                    onRemoteFinder = {},
                    onFileTransfer = {},
                    fileTransferEnabled = false,
                    fileTransferDisabledReason = "File transfer is disabled",
                    clipboardEnabled = false,
                    clipboardDisabledReason = "Clipboard access is not allowed.",
                    remoteFilesSupported = false,
                    onToggleCollab = {},
                    onToggleAudio = {},
                    onToggleWatchOnly = {},
                    onSelectPointerMode = {},
                    pointerMode = RemotePointerMode.TRACKPAD,
                    collaborationSupported = false,
                    collaborationEnabled = false,
                    audioEnabled = false,
                    watchOnlyMode = false,
                    viewportBarVisible = false,
                    keyboardSupported = false,
                    onChat = null,
                    onScreenshot = {},
                    placement = SessionToolbarPlacement.Header,
                )
            }
        }
        try {
            scene.settle()
            val paste = scene.nodes().first { it.hasText("Paste") && it.config.contains(SemanticsProperties.Disabled) }
            assertNotNull(paste.config.getOrNull(SemanticsProperties.Disabled))
            assertEquals(
                l10n(Res.string.common_unavailable, "Clipboard access is not allowed."),
                paste.config.getOrNull(SemanticsProperties.StateDescription),
            )
            assertFalse(scene.nodes().any { it.hasText(l10n(Res.string.sui_send_file)) })
            assertTrue(events.isEmpty())
        } finally {
            scene.close()
        }
    }
}
