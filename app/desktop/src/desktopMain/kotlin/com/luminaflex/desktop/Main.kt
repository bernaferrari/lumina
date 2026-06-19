package com.luminaflex.desktop

import androidx.compose.runtime.remember
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.luminaflex.engine.rust.NativeLibraryLoader
import com.luminaflex.ui.LuminaApp
import com.luminaflex.ui.di.startLuminaKoin
import com.luminaflex.ui.platform.DesktopHostTray
import com.luminaflex.ui.platform.DesktopSessionWindowHost

fun main() = application {
    NativeLibraryLoader.ensureLoaded()
    startLuminaKoin()

    val windowState = rememberWindowState(width = 1280.dp, height = 800.dp)

    DesktopHostTray(
        onOpenApp = {
            windowState.isMinimized = false
        },
        onQuit = ::exitApplication,
    )

    Window(
        onCloseRequest = ::exitApplication,
        title = "LuminaFlex",
        state = windowState,
    ) {
        val sessionWindowHost = remember(windowState, window) {
            DesktopSessionWindowHost(windowState, window)
        }
        LuminaApp(sessionWindowHost = sessionWindowHost, logAppClose = true)
    }
}