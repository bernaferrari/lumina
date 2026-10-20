package com.lumina.ui.components.session

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionMenuItem
import com.lumina.engine.protocol.DesktopCompanionShortcut
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.DesktopCompanionTheme
import com.lumina.engine.protocol.DesktopCompanionWindow
import com.lumina.engine.protocol.DesktopCompanionWorkspace

/**
 * Static desktop harness for visual QA. It intentionally uses the same
 * protocol models as the live deck and never claims to represent a backend.
 * Invoke this composable from a local desktop preview host when reviewing the
 * compact control surface.
 */
@Composable
internal fun SessionControlDeckPreview(
    nativeVideo: NativeDeckVideo? = null,
    watchOnly: Boolean = false,
    videoStalled: Boolean = false,
    performanceOverlay: (@Composable (androidx.compose.ui.Modifier) -> Unit)? = null,
) {
    SessionControlDeck(
        visible = true,
        fullScreen = true,
        nativeVideo = nativeVideo,
        videoStalled = videoStalled,
        performanceGraphsVisible = performanceOverlay != null,
        onPerformanceGraphsChange = {},
        performanceOverlay = performanceOverlay,
        sessionInputAvailable = nativeVideo != null,
        hostName = "Omarchy",
        favorites = listOf(
            com.lumina.domain.model.CompanionFavorite(
                com.lumina.domain.model.CompanionFavoriteSource.SHORTCUT,
                "semantic:fullscreen",
                "Fullscreen",
            ),
            com.lumina.domain.model.CompanionFavorite(
                com.lumina.domain.model.CompanionFavoriteSource.MENU,
                "omarchy:trigger:toggle:nightlight",
                "Nightlight",
            ),
        ),
        snapshot = if (java.lang.Boolean.getBoolean(
                "companion.preview.windows",
            )
        ) {
            sampleDesktopCompanionSnapshot.copy(capabilities = listOf("move_window_to_workspace"))
        } else {
            sampleDesktopCompanionSnapshot
        },
        loading = false,
        errorMessage = null,
        watchOnly = watchOnly,
        onRefresh = {},
        onDismiss = {},
        onDisconnect = {},
        onInvokeAction = {},
    )
}

private val sampleDesktopCompanionSnapshot =
    DesktopCompanionSnapshot(
        schema = 1,
        supported = true,
        message = "Tokyo Night · Hyprland",
        theme = DesktopCompanionTheme(
            name = "Tokyo Night",
            background = "#1A1B26",
            foreground = "#C0CAF5",
            accent = "#7AA2F7",
        ),
        workspaces = listOf(
            DesktopCompanionWorkspace(1, "web", active = true, windows = 2),
            DesktopCompanionWorkspace(2, "code", active = false, windows = 1),
            DesktopCompanionWorkspace(3, "chat", active = false, windows = 3),
        ),
        windows = listOf(
            DesktopCompanionWindow("0x01", "Remote session", "Alacritty", 1, focused = true, x = 0, y = 0, width = 1280, height = 1440),
            DesktopCompanionWindow("0x02", "Lumina", "Chromium", 1, focused = false, x = 1280, y = 0, width = 1280, height = 1440),
            DesktopCompanionWindow("0x03", "main.kt", "Neovim", 2, focused = false, x = 1280, y = 0, width = 1280, height = 1440),
        ),
        shortcuts = listOf(
            DesktopCompanionShortcut("semantic:floating", "Toggle floating", ""),
            DesktopCompanionShortcut("focus_left", "Focus left", "Super + ←"),
            DesktopCompanionShortcut("semantic:fullscreen", "Fullscreen", "Super + F"),
            DesktopCompanionShortcut("focus_right", "Focus right", "Super + →"),
        ),
        menu = listOf(
            DesktopCompanionMenuItem("omarchy:trigger", label = "Trigger"),
            DesktopCompanionMenuItem("omarchy:trigger:toggle", "omarchy:trigger", "Toggle"),
            DesktopCompanionMenuItem(
                "omarchy:trigger:toggle:nightlight",
                "omarchy:trigger:toggle",
                "Nightlight",
                action = DesktopCompanionAction("menu_action", "trigger.toggle.nightlight"),
            ),
            DesktopCompanionMenuItem("omarchy:style", label = "Style"),
            DesktopCompanionMenuItem("omarchy:style:theme", "omarchy:style", "Theme"),
            DesktopCompanionMenuItem(
                "omarchy:style:theme:tokyo-night",
                "omarchy:style:theme",
                "Tokyo Night",
                action = DesktopCompanionAction("theme", "tokyo-night"),
            ),
        ),
        capabilities = listOf("move_window_to_workspace", "remote_navigation"),
        videoEnabled = false,
    )

/** Render the actual Compose component with fixture data, without opening a window. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
fun main() {
    val width = System.getProperty("companion.preview.width", "430").toInt()
    val height = System.getProperty("companion.preview.height", "850").toInt()
    val image = androidx.compose.ui.renderComposeScene(width, height, androidx.compose.ui.unit.Density(1f)) {
        com.lumina.ui.theme.LuminaTheme(darkTheme = true, dynamicColor = false) {
            if (java.lang.Boolean.getBoolean("companion.preview.menu")) {
                androidx.compose.material3.Surface(
                    modifier = androidx.compose.ui.Modifier.fillMaxSize(),
                    color = androidx.compose.ui.graphics.Color(0xFF1A1B26),
                    contentColor = androidx.compose.ui.graphics.Color(0xFFC0CAF5),
                ) {
                    androidx.compose.foundation.layout.Column(
                        modifier = androidx.compose.ui.Modifier.padding(16.dp),
                        verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp),
                    ) {
                        CompanionMenu(
                            sampleDesktopCompanionSnapshot.menu,
                            true,
                            androidx.compose.ui.graphics.Color(
                                0xFFC0CAF5,
                            ),
                            androidx.compose.ui.graphics.Color(0xFF7AA2F7),
                            {
                            },
                            onDismiss = {},
                        )
                    }
                }
            } else {
                SessionControlDeckPreview()
            }
        }
    }
    val output = java.io.File(System.getProperty("companion.preview.path", "/tmp/lumina-companion-preview.png"))
    output.parentFile.mkdirs()
    output.writeBytes(checkNotNull(image.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)).bytes)
    image.close()
}
