package com.luminaflex.desktop

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.luminaflex.engine.rust.NativeLibraryLoader
import com.luminaflex.ui.LuminaApp
import com.luminaflex.ui.di.startLuminaKoin
import com.luminaflex.ui.platform.DesktopHostLauncher
import com.luminaflex.ui.platform.DesktopHostTray
import com.luminaflex.ui.platform.DesktopSessionWindowHost
import com.luminaflex.ui.platform.DesktopWindowController

fun main() = application {
    NativeLibraryLoader.ensureLoaded()
    startLuminaKoin()

    val windowState = rememberWindowState(width = 1280.dp, height = 800.dp)

    DesktopHostTray(
        onOpenApp = { DesktopWindowController.showAndFocus() },
        onQuit = {
            DesktopHostLauncher.stop()
            exitApplication()
        },
    )

    Window(
        onCloseRequest = { DesktopWindowController.hideToTray() },
        title = "LuminaFlex",
        state = windowState,
        visible = DesktopWindowController.isWindowVisible,
    ) {
        DisposableEffect(window) {
            DesktopWindowController.attach(window)
            onDispose { DesktopWindowController.detach() }
        }

        val sessionWindowHost = remember(windowState, window) {
            DesktopSessionWindowHost(windowState, window)
        }
        LuminaApp(sessionWindowHost = sessionWindowHost, logAppClose = true)
    }
}