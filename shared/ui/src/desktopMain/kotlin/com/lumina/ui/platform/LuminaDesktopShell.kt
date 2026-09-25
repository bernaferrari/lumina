package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowState
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.repository.ConfigRepository
import com.lumina.ui.LuminaApp
import org.koin.compose.koinInject

@Composable
fun ApplicationScope.LuminaDesktopShell(windowState: WindowState, defaultSize: DpSize = DpSize(1280.dp, 800.dp), onQuit: () -> Unit) {
    val configRepository: ConfigRepository = koinInject()
    val config by configRepository.observeConfig().collectAsState(initial = LuminaConfig())
    val hostSharing by DesktopHostLauncher.current.isRunning.collectAsState()
    val showTray = shouldShowDesktopTray(config.app, hostSharing)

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

    if (showTray) {
        DesktopHostTray(
            onOpenApp = { DesktopWindowController.showAndFocus() },
            onQuit = {
                // Synchronous: the process dies with the JVM, so the agent
                // must be torn down before exitApplication runs or it is
                // orphaned (the fire-and-forget stop() raced the exit).
                DesktopHostLauncher.current.stopSharingAndWait()
                onQuit()
            },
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
        title = "Lumina",
        state = windowState,
        visible = DesktopWindowController.isWindowVisible,
    ) {
        DisposableEffect(window) {
            DesktopWindowController.attach(window)
            onDispose { DesktopWindowController.detach() }
        }

        val sessionWindowHost = remember(windowState, window) {
            DesktopSessionWindowHost(windowState, window, defaultSize.width, defaultSize.height)
        }
        LuminaApp(sessionWindowHost = sessionWindowHost, logAppClose = true)
    }
}
