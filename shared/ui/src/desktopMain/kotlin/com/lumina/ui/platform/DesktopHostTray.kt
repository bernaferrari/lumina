package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.rememberTrayState
import org.jetbrains.skia.Image

@Composable
fun ApplicationScope.DesktopHostTray(onOpenApp: () -> Unit, onQuit: () -> Unit) {
    val running by DesktopHostLauncher.current.isRunning.collectAsState()
    val trayState = rememberTrayState()
    val icon = if (System.getProperty("os.name").orEmpty().contains("mac", ignoreCase = true)) {
        rememberVectorPainter(macTrayIcon)
    } else {
        remember { loadTrayIcon() }
    }

    Tray(
        icon = icon,
        state = trayState,
        tooltip = if (running) "Lumina — sharing screen" else "Lumina",
        menu = {
            if (running) {
                Item(
                    text = "Sharing screen",
                    enabled = false,
                    onClick = {},
                )
                Item(
                    text = "Stop sharing",
                    onClick = { DesktopHostLauncher.current.stop() },
                )
            } else {
                Item(
                    text = "Start sharing…",
                    onClick = { DesktopHostSharingUi.openOnboarding() },
                )
            }
            Separator()
            Item(
                text = "Open Lumina",
                onClick = onOpenApp,
            )
            Separator()
            Item(
                text = "Quit",
                onClick = onQuit,
            )
        },
    )
}

// Transparent background and one ink color: macOS uses the alpha mask to tint the menu bar icon.
private val macTrayIcon = ImageVector.Builder(
    name = "LuminaMenuBar",
    defaultWidth = 18.dp,
    defaultHeight = 18.dp,
    viewportWidth = 24f,
    viewportHeight = 24f,
).apply {
    path(stroke = SolidColor(Color.Black), strokeLineWidth = 2f) {
        moveTo(7f, 3f)
        lineTo(17f, 3f)
        lineTo(21f, 7f)
        lineTo(21f, 17f)
        lineTo(17f, 21f)
        lineTo(7f, 21f)
        lineTo(3f, 17f)
        lineTo(3f, 7f)
        close()
        moveTo(12f, 8f)
        lineTo(12f, 16f)
        moveTo(8f, 12f)
        lineTo(16f, 12f)
    }
}.build()

private fun loadTrayIcon(): BitmapPainter {
    val bytes = Thread.currentThread().contextClassLoader
        ?.getResourceAsStream("tray-icon.png")
        ?.readBytes()
    if (bytes != null) {
        return BitmapPainter(Image.makeFromEncoded(bytes).toComposeImageBitmap())
    }
    return BitmapPainter(ImageBitmap(16, 16))
}
