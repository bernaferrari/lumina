package com.luminaflex.ui.platform

import com.luminaflex.domain.model.AppSettings

/** When the menu bar / system tray icon should be visible. */
fun shouldShowDesktopTray(settings: AppSettings, hostSharing: Boolean): Boolean {
    if (!isDesktopTrayEnvironmentSupported()) return false
    return settings.menuBarIconEnabled || hostSharing
}

fun isDesktopTrayEnvironmentSupported(): Boolean =
    runCatching {
        Class.forName("androidx.compose.ui.window.Tray_desktopKt")
            .getMethod("isTraySupported")
            .invoke(null) as Boolean
    }.getOrDefault(false)

fun updateBackgroundDockVisibility(
    settings: AppSettings,
    windowVisible: Boolean,
    hostSharing: Boolean,
    trayVisible: Boolean,
) {
    if (!windowVisible &&
        settings.hideDockWhenBackgrounded &&
        trayVisible
    ) {
        MacDockController.setDockIconVisible(false)
    } else {
        MacDockController.setDockIconVisible(true)
    }
}