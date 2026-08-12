package com.luminaflex.ui.platform

actual val supportsMenuBarIconSetting: Boolean = true

actual fun menuBarIconSettingTitle(): String {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return if (os.contains("mac")) "Show menu bar icon" else "Show system tray icon"
}

actual fun menuBarIconSettingDescription(): String {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return if (os.contains("mac")) {
        "Keep sharing controls in the menu bar."
    } else {
        "Keep sharing controls in the system tray."
    }
}

actual fun hideDockWhenBackgroundedDescription(): String = "Keep LuminaFlex in the menu bar when its window is closed."

actual val supportsHideDockWhenBackgrounded: Boolean =
    System.getProperty("os.name").orEmpty().lowercase().contains("mac")
