package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowState
import com.lumina.domain.repository.ConfigRepository
import com.lumina.ui.LuminaApp
import com.lumina.ui.config.collectConfigAsState
import com.lumina.ui.res.Res
import com.lumina.ui.res.platform_lumina
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject

@Composable
fun ApplicationScope.LuminaDesktopShell(
    windowState: WindowState,
    defaultSize: DpSize = DpSize(1280.dp, 800.dp),
    onQuit: () -> Unit,
    initialDeepLink: String? = null,
    deepLinkRevision: Int = 0,
) {
    val l10nLumina = stringResource(Res.string.platform_lumina)
    val configRepository: ConfigRepository = koinInject()
    val config by configRepository.collectConfigAsState()
    val hostSharing by DesktopHostLauncher.current.isRunning.collectAsState()
    val showTray = shouldShowDesktopTray(config.app, hostSharing)
    var windowReady by remember { mutableStateOf(false) }

    LaunchedEffect(
        config.app.hideDockWhenBackgrounded,
        DesktopWindowController.isWindowVisible,
        showTray,
    ) {
        updateBackgroundDockVisibility(
            settings = config.app,
            windowVisible = DesktopWindowController.isWindowVisible,
            hostSharing = hostSharing,
            trayVisible = showTray,
        )
    }

    Window(
        onCloseRequest = {
            if (showTray || hostSharing) {
                DesktopWindowController.hideToTray()
            } else {
                // Covers close-during-startup too: an in-flight start holds
                // the sharing mutex, and stopSharingAndWait waits it out and
                // destroys the freshly launched agent instead of orphaning it.
                DesktopHostLauncher.current.stopSharingAndWait()
                onQuit()
            }
        },
        title = l10nLumina,
        state = windowState,
        visible = DesktopWindowController.isWindowVisible,
    ) {
        DisposableEffect(window) {
            DesktopWindowController.attach(window)
            windowReady = true
            onDispose {
                windowReady = false
                DesktopWindowController.detach()
            }
        }

        val sessionWindowHost = remember(windowState, window) {
            DesktopSessionWindowHost(windowState, window, defaultSize.width, defaultSize.height)
        }
        LuminaApp(
            sessionWindowHost = sessionWindowHost,
            logAppClose = true,
            initialDeepLink = initialDeepLink,
            deepLinkRevision = deepLinkRevision,
        )
    }

    // Tray image conversion requires the graphics implementation registered
    // by a Compose window. Creating the tray first crashes app startup.
    if (showTray && windowReady) {
        DesktopHostTray(
            onOpenApp = { DesktopWindowController.showAndFocus() },
            onQuit = {
                // The process dies with the JVM; stop synchronously so the
                // sharing agent cannot be left running after Quit.
                DesktopHostLauncher.current.stopSharingAndWait()
                onQuit()
            },
        )
    }
}
