package com.lumina.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.lumina.domain.model.RemoteDisplay
import com.lumina.engine.protocol.RemoteDirShortcut
import com.lumina.engine.protocol.RemoteDirectoryListing
import com.lumina.engine.protocol.RemoteFileEntry
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.theme.omarchyWebsiteTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/** Session tools open as centred panels on desktop, all in the one dialog frame. */
@OptIn(ExperimentalComposeUiApi::class)
class ToolSheetGalleryTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    private fun render(name: String, vararg expected: String, content: @Composable () -> Unit) {
        val scene = ImageComposeScene(1280, 800, Density(1f)) {
            LuminaTheme(colorSchemeOverride = omarchyWebsiteTheme("omarchy:tokyo-night")!!.colorScheme()) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) { content() }
            }
        }
        try {
            Snapshot.sendApplyNotifications()
            scene.render(System.nanoTime())
            val texts = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
                .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }
            expected.forEach { assertTrue(it in texts, "$name shows $it") }
            System.getenv("LUMINA_ONBOARDING_SCREENSHOTS")?.let { dir ->
                File(dir).mkdirs()
                File(dir, "tool-$name.png").writeBytes(scene.render(System.nanoTime() + 1_000_000_000).encodeToData()!!.bytes)
            }
        } finally {
            scene.close()
        }
    }

    @Test fun keyboard() = render("keyboard", "Keyboard") {
        LuminaRemoteKeyboardSheet(visible = true, onDismiss = {}, onSendText = { _, _ -> }, onReadClipboard = { null })
    }

    @Test fun displays() = render("displays", "Displays", "DP-1", "HDMI-A-1") {
        LuminaDisplayPickerSheet(
            visible = true,
            displays = listOf(RemoteDisplay(0, 2560, 1440, "DP-1", primary = true), RemoteDisplay(1, 1920, 1080, "HDMI-A-1")),
            selectedIndex = 0,
            onDismiss = {},
            onSelect = {},
        )
    }

    @Test fun files() = render("files", "Remote files", "lumina", "notes.md") {
        LuminaRemoteFinderSheet(
            visible = true,
            loading = false,
            listing = RemoteDirectoryListing(
                currentPath = "/home/omarchy/Projects",
                parentPath = "/home/omarchy",
                entries = listOf(
                    RemoteFileEntry("lumina", "/home/omarchy/Projects/lumina", true, 0),
                    RemoteFileEntry("notes.md", "/home/omarchy/Projects/notes.md", false, 4_096),
                    RemoteFileEntry("screenshot.png", "/home/omarchy/Projects/screenshot.png", false, 812_000),
                ),
                shortcuts = listOf(
                    RemoteDirShortcut("home", "Home", "/home/omarchy"),
                    RemoteDirShortcut("projects", "Projects", "/home/omarchy/Projects"),
                    RemoteDirShortcut("downloads", "Downloads", "/home/omarchy/Downloads"),
                ),
            ),
            onDismiss = {}, onRefresh = {}, onNavigateUp = {}, onOpenPath = {}, onDownloadFile = {}, onUploadHere = {},
        )
    }
}
