package com.luminaflex.ui.platform

actual fun desktopHostEntryHint(): String {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return if (os.contains("mac")) {
        "Share from the menu bar icon (optional — turn off in Settings → Background)."
    } else {
        "Share from the system tray icon (optional — turn off in Settings → Background)."
    }
}
