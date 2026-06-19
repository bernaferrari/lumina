package com.luminaflex.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.rememberTrayState
import org.jetbrains.skia.Image
import java.io.File

@Composable
fun ApplicationScope.DesktopHostTray(
    onOpenApp: () -> Unit,
    onQuit: () -> Unit,
) {
    val running by DesktopHostLauncher.isRunning.collectAsState()
    val trayState = rememberTrayState()
    val icon = remember { loadTrayIcon() }

    Tray(
        icon = icon,
        state = trayState,
        tooltip = if (running) "LuminaFlex — sharing screen" else "LuminaFlex",
        menu = {
            if (running) {
                Item(
                    text = "Sharing screen",
                    enabled = false,
                    onClick = {},
                )
                Item(
                    text = "Stop sharing",
                    onClick = { DesktopHostLauncher.stop() },
                )
            } else {
                Item(
                    text = "Start sharing…",
                    onClick = { DesktopHostSharingUi.openOnboarding() },
                )
            }
            Separator()
            Item(
                text = "Open LuminaFlex",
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

private fun loadTrayIcon(): BitmapPainter {
    val candidates = listOf(
        File(System.getProperty("user.dir"), "app/web/icons/icon-32.png"),
        File(System.getProperty("user.dir"), "app/web/extension/icons/icon32.png"),
    )
    val bytes = candidates.firstOrNull { it.isFile }?.readBytes()
        ?: return BitmapPainter(ImageBitmap(16, 16))
    val skiaImage = Image.makeFromEncoded(bytes)
    return BitmapPainter(skiaImage.toComposeImageBitmap())
}