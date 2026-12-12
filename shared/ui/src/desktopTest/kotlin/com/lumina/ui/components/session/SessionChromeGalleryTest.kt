package com.lumina.ui.components.session

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.RemotePointerMode
import com.lumina.ui.components.LuminaSessionFloatingToolbar
import com.lumina.ui.components.SessionToolbarPlacement
import com.lumina.ui.res.Res
import com.lumina.ui.res.common_disconnect
import com.lumina.ui.res.common_more
import com.lumina.ui.res.sui_tool_group_input
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.theme.omarchyWebsiteTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Renders the connected session chrome over a stand-in desktop, for design review. */
@OptIn(ExperimentalComposeUiApi::class)
class SessionChromeGalleryTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    @Test fun connectedChromeAndToolsPanel() {
        for ((width, height) in listOf(1280 to 800, 390 to 800)) {
            val scene = ImageComposeScene(width, height, Density(1f)) {
                LuminaTheme(colorSchemeOverride = omarchyWebsiteTheme("omarchy:tokyo-night")!!.colorScheme()) {
                    Box(Modifier.fillMaxSize()) {
                        Canvas(Modifier.fillMaxSize()) {
                            // A plain stand-in for a remote Hyprland desktop.
                            drawRect(Color(0xFF1A1B26))
                            drawRect(Color(0xFF16161E), Offset(0f, 0f), Size(size.width, 26f))
                            drawRect(Color(0xFF24283B), Offset(40f, 80f), Size(size.width * 0.55f, size.height * 0.7f))
                            drawRect(Color(0xFF24283B), Offset(size.width * 0.6f, 80f), Size(size.width * 0.36f, size.height * 0.34f))
                            drawRect(
                                Color(0xFF24283B),
                                Offset(size.width * 0.6f, size.height * 0.48f),
                                Size(
                                    size.width * 0.36f,
                                    size.height * 0.3f,
                                ),
                            )
                        }
                        val desktop = width >= 840
                        val tools: @Composable (SessionToolbarPlacement, Modifier) -> Unit = { placement, modifier ->
                            LuminaSessionFloatingToolbar(
                                onDisconnect = {}, onCycleDisplay = {}, onToggleViewport = {},
                                onClipboard = {}, onRemoteFinder = {}, onFileTransfer = {}, onToggleCollab = {}, onToggleAudio = {},
                                onToggleWatchOnly = {}, onSelectPointerMode = {}, pointerMode = RemotePointerMode.TRACKPAD,
                                collaborationSupported = true, collaborationEnabled = false, audioSupported = true, audioEnabled = true,
                                watchOnlyMode = false, viewportBarVisible = false, onToggleKeyboard = {},
                                recordingSupported = true, onToggleRecording = {},
                                fileTransferLabel = "Send file", clipboardLabel = "Paste",
                                placement = placement, modifier = modifier,
                            )
                        }
                        SessionHeaderBar(
                            title = "Studio",
                            connectionStatus = ConnectionStatus.CONNECTED,
                            onBack = {},
                            onToggleToolbar = {},
                            toolbarVisible = true,
                            companionAvailable = true,
                            tools = if (desktop) ({ tools(SessionToolbarPlacement.Header, Modifier) }) else null,
                            modifier = Modifier.align(Alignment.TopCenter),
                        )
                        if (!desktop) tools(SessionToolbarPlacement.Dock, Modifier.align(Alignment.BottomCenter).padding(16.dp))
                    }
                }
            }
            try {
                fun draw() {
                    Snapshot.sendApplyNotifications()
                    scene.render(System.nanoTime()).close()
                }
                fun save(name: String) {
                    System.getenv("LUMINA_ONBOARDING_SCREENSHOTS")?.let { path ->
                        File(path).mkdirs()
                        scene.render(System.nanoTime()).use { image ->
                            image.encodeToData()!!.use { data -> File(path, "$name-$width.png").writeBytes(data.bytes) }
                        }
                    }
                }
                draw()
                save("session-connected")
                // The header renders the label as text. The compact dock exposes an icon's accessible name.
                val label = l10n(Res.string.common_more)
                val more = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }.singleOrNull { node ->
                    node.config.getOrNull(SemanticsActions.OnClick) != null &&
                        descendants(node).any {
                            it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { text -> text.text == label } ||
                                label in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                        }
                }
                assertNotNull(more, "Expected one accessible More action at width $width")
                assertTrue(more.config[SemanticsActions.OnClick].action!!.invoke(), "More accepts clicks at width $width")
                repeat(20) { draw() }
                Thread.sleep(400)
                draw()
                save("session-tools")
                val texts = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
                    .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }
                assertTrue(l10n(Res.string.sui_tool_group_input) in texts, "More shows the Input group at width $width")
                assertTrue(l10n(Res.string.common_disconnect) in texts, "More shows Disconnect at width $width")
            } finally {
                scene.close()
            }
        }
    }
}
