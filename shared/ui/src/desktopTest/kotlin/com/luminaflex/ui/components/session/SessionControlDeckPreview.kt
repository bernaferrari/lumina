package com.luminaflex.ui.components.session

import androidx.compose.runtime.Composable
import com.luminaflex.engine.protocol.DesktopCompanionAction
import com.luminaflex.engine.protocol.DesktopCompanionShortcut
import com.luminaflex.engine.protocol.DesktopCompanionSnapshot
import com.luminaflex.engine.protocol.DesktopCompanionTheme
import com.luminaflex.engine.protocol.DesktopCompanionWindow
import com.luminaflex.engine.protocol.DesktopCompanionWorkspace

/**
 * Static desktop harness for visual QA. It intentionally uses the same
 * protocol models as the live deck and never claims to represent a backend.
 * Invoke this composable from a local desktop preview host when reviewing the
 * compact control surface.
 */
@Composable
fun SessionControlDeckPreview() {
    SessionControlDeck(
        visible = true,
        snapshot = sampleDesktopCompanionSnapshot,
        loading = false,
        errorMessage = null,
        watchOnly = false,
        onRefresh = {},
        onDismiss = {},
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
            DesktopCompanionWindow("0x01", "Remote session", "Alacritty", 1, focused = true),
            DesktopCompanionWindow("0x02", "LuminaFlex", "Chromium", 1, focused = false),
            DesktopCompanionWindow("0x03", "main.kt", "Neovim", 2, focused = false),
        ),
        shortcuts = listOf(
            DesktopCompanionShortcut("focus_left", "Focus left", "focus-left"),
            DesktopCompanionShortcut("fullscreen", "Fullscreen", "fullscreen"),
            DesktopCompanionShortcut("focus_right", "Focus right", "focus-right"),
        ),
        videoEnabled = false,
    )

/** Render the actual Compose component with fixture data, without opening a window. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
fun main() {
    val image = androidx.compose.ui.renderComposeScene(860, 1700, androidx.compose.ui.unit.Density(2f)) {
        androidx.compose.material3.MaterialTheme(colorScheme = androidx.compose.material3.darkColorScheme()) {
            SessionControlDeckPreview()
        }
    }
    val output = java.io.File(System.getProperty("companion.preview.path", "/tmp/lumina-companion-preview.png"))
    output.parentFile.mkdirs()
    output.writeBytes(checkNotNull(image.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)).bytes)
    image.close()
}
