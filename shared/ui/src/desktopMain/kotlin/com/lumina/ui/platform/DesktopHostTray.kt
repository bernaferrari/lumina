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
import com.lumina.ui.res.Res
import com.lumina.ui.res.platform_lumina
import com.lumina.ui.res.platform_lumina_sharing_screen
import com.lumina.ui.res.platform_open_lumina
import com.lumina.ui.res.platform_quit
import com.lumina.ui.res.platform_sharing_screen
import com.lumina.ui.res.platform_start_sharing
import com.lumina.ui.res.platform_stop_sharing
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.skia.Image

@Composable
fun ApplicationScope.DesktopHostTray(onOpenApp: () -> Unit, onQuit: () -> Unit) {
    val l10nLuminaSharingScreen = stringResource(Res.string.platform_lumina_sharing_screen)
    val l10nLumina = stringResource(Res.string.platform_lumina)
    val l10nSharingScreen = stringResource(Res.string.platform_sharing_screen)
    val l10nStopSharing = stringResource(Res.string.platform_stop_sharing)
    val l10nStartSharing = stringResource(Res.string.platform_start_sharing)
    val l10nOpenLumina = stringResource(Res.string.platform_open_lumina)
    val l10nQuit = stringResource(Res.string.platform_quit)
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
        tooltip = if (running) l10nLuminaSharingScreen else l10nLumina,
        menu = {
            if (running) {
                Item(
                    text = l10nSharingScreen,
                    enabled = false,
                    onClick = {},
                )
                Item(
                    text = l10nStopSharing,
                    onClick = { DesktopHostLauncher.current.stop() },
                )
            } else {
                Item(
                    text = l10nStartSharing,
                    onClick = { DesktopHostSharingUi.openOnboarding() },
                )
            }
            Separator()
            Item(
                text = l10nOpenLumina,
                onClick = onOpenApp,
            )
            Separator()
            Item(
                text = l10nQuit,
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
