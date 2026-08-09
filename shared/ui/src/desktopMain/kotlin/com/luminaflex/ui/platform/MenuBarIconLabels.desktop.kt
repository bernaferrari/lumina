package com.luminaflex.ui.platform

actual val supportsMenuBarIconSetting: Boolean = true

actual fun menuBarIconSettingTitle(): String {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return if (os.contains("mac")) "Show menu bar icon" else "Show system tray icon"
}

actual fun menuBarIconSettingDescription(): String {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return if (os.contains("mac")) {
        "Quick access to share this Mac from the top menu bar. The icon still appears while you are sharing, even if this is off."
    } else {
        "Quick access to share this PC from the system tray. The icon still appears while you are sharing, even if this is off."
    }
}

actual fun hideDockWhenBackgroundedDescription(): String =
    "Hide the Dock icon when the window is closed. Open the app from the menu bar icon."

actual val supportsHideDockWhenBackgrounded: Boolean =
    System.getProperty("os.name").orEmpty().lowercase().contains("mac")
