package com.luminaflex.ui.platform

actual fun desktopHostEntryHint(): String {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return if (os.contains("mac")) {
        "Share this computer from the menu bar icon."
    } else {
        "Share this computer from the system tray icon."
    }
}