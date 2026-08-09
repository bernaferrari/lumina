package com.luminaflex.desktop

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.luminaflex.engine.rust.NativeLibraryLoader
import com.luminaflex.ui.di.startLuminaKoin
import com.luminaflex.ui.platform.LuminaDesktopShell

fun main() = application {
    NativeLibraryLoader.ensureLoaded()
    startLuminaKoin()

    val windowState = rememberWindowState(width = 1280.dp, height = 800.dp)

    LuminaDesktopShell(
        windowState = windowState,
        defaultSize = DpSize(1280.dp, 800.dp),
        onQuit = ::exitApplication,
    )
}
