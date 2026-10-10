package com.lumina.desktop

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.lumina.domain.platform.migrateLegacyLuminaFlexDirectory
import com.lumina.engine.rust.NativeLibraryLoader
import com.lumina.ui.di.startLuminaKoin
import com.lumina.ui.platform.DesktopHostLauncher
import com.lumina.ui.platform.DesktopWindowController
import com.lumina.ui.platform.LuminaDesktopShell
import com.lumina.ui.platform.startDesktopUpdates
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.awt.Desktop
import java.awt.EventQueue
import java.io.File
import java.time.Instant

private data class DesktopLink(val uri: String? = null, val revision: Int = 0)

fun main(args: Array<String>) {
    configureDesktopRendering()
    installDesktopCrashLog()
    // Run before the local invitation endpoint creates a directory under ~/.lumina.
    migrateLegacyLuminaFlexDirectory()
    val links = MutableStateFlow(DesktopLink())
    val activate: (String?) -> Unit = { uri ->
        if (uri != null) links.update { DesktopLink(uri, it.revision + 1) }
        EventQueue.invokeLater { DesktopWindowController.showAndFocus() }
    }
    val instance = DesktopInvitationInstance.launch(DesktopInvitationInstance.runtimeDirectory(), args, activate) ?: return
    if (Desktop.isDesktopSupported()) {
        val desktop = Desktop.getDesktop()
        if (desktop.isSupported(Desktop.Action.APP_OPEN_URI)) {
            desktop.setOpenURIHandler { event ->
                DesktopInvitationInstance.parseDesktopInvitation(event.uri.toString())?.let(activate)
            }
        }
    }
    try {
        // Once per process: application {} recomposes whenever a link arrives.
        NativeLibraryLoader.ensureLoaded()
        startLuminaKoin()
        // The sharing host agent lives in :host-agent, which only this app can see.
        DesktopHostLauncher.install(DesktopHostAgentLauncher)
        startDesktopUpdates()
        application {
            val link by links.collectAsState()
            val windowState = rememberWindowState(width = 1280.dp, height = 800.dp)

            LuminaDesktopShell(
                windowState = windowState,
                defaultSize = DpSize(1280.dp, 800.dp),
                onQuit = ::exitApplication,
                initialDeepLink = link.uri,
                deepLinkRevision = link.revision,
            )
        }
    } finally {
        instance.close()
    }
}

internal fun configureDesktopRendering() {
    // Set before AWT creates its tray peer: macOS owns template tinting, including dark mode.
    if (System.getProperty("os.name").orEmpty().contains("mac", ignoreCase = true)) {
        System.setProperty("apple.awt.enableTemplateImages", "true")
    }
    // Blend protocol adapter surfaces with Compose controls. Component layers avoid the preview
    // window-layer geometry bug when dialogs and menus measure their content.
    System.setProperty("compose.interop.blending", "true")
    System.setProperty("compose.layers.type", "COMPONENT")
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
