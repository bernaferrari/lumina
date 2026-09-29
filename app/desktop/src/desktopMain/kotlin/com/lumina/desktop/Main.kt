package com.lumina.desktop

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.lumina.domain.platform.migrateLegacyLuminaFlexDirectory
import com.lumina.engine.rust.NativeLibraryLoader
import com.lumina.ui.di.startLuminaKoin
import com.lumina.ui.platform.DesktopHostLauncher
import com.lumina.ui.platform.LuminaDesktopShell
import java.io.File
import java.time.Instant

fun main() {
    installDesktopCrashLog()
    application {
        // One-time LuminaFlex → Lumina rename migration: must run before anything
        // resolves paths under ~/.lumina (config, DB, credential key).
        migrateLegacyLuminaFlexDirectory()
        NativeLibraryLoader.ensureLoaded()
        startLuminaKoin()
        // The sharing host agent lives in :host-agent, which only this app can see.
        DesktopHostLauncher.install(DesktopHostAgentLauncher)

        val windowState = rememberWindowState(width = 1280.dp, height = 800.dp)

        LuminaDesktopShell(
            windowState = windowState,
            defaultSize = DpSize(1280.dp, 800.dp),
            onQuit = ::exitApplication,
        )
    }
}

private fun installDesktopCrashLog() {
    val log = File(System.getProperty("user.home"), ".lumina/logs/desktop-crashes.log")
    Thread.setDefaultUncaughtExceptionHandler { thread, error ->
        runCatching {
            log.parentFile.mkdirs()
            if (log.length() > 256 * 1024) log.writeText("")
            log.appendText("${Instant.now()} ${thread.name}\n${error.stackTraceToString()}\n")
        }
        error.printStackTrace()
    }
}
