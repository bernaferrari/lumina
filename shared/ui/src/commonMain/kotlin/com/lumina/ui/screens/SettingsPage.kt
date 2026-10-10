package com.lumina.ui.screens

import androidx.compose.ui.graphics.vector.ImageVector
import com.lumina.ui.components.home.OmarchyHomeIcons

internal enum class SettingsPage(val route: String, val title: String, val summary: String, val icon: ImageVector) {
    Overview(
        route = "overview",
        title = "Settings",
        summary = "Make Lumina work the way you do.",
        icon = OmarchyHomeIcons.Sliders,
    ),
    Streaming(
        route = "streaming",
        title = "Picture & sound",
        summary = "Picture quality and smooth playback.",
        icon = OmarchyHomeIcons.Monitor,
    ),
    Network(
        route = "network",
        title = "Connections",
        summary = "Nearby computers, remote access, and reconnecting.",
        icon = OmarchyHomeIcons.Signal,
    ),
    Security(
        route = "security",
        title = "Sharing & privacy",
        summary = "App lock and access rules.",
        icon = OmarchyHomeIcons.Lock,
    ),
    TrustedDevices(
        route = "trusted-devices",
        title = "Allowed computers",
        summary = "Limit which computers Lumina connects to.",
        icon = OmarchyHomeIcons.Shield,
    ),
    App(
        route = "app",
        title = "Appearance",
        summary = "Themes, colors, and display mode.",
        icon = OmarchyHomeIcons.Theme,
    ),
    Advanced(
        route = "advanced",
        title = "Developer tools",
        summary = "Diagnostics, logs, TURN server, and experiments.",
        icon = OmarchyHomeIcons.Sliders,
    ),
    Updates(
        route = "updates",
        title = "Updates",
        summary = "New releases and automatic update checks.",
        icon = OmarchyHomeIcons.Refresh,
    ),
    ;

    companion object {
        fun fromRoute(route: String?): SettingsPage = entries.firstOrNull { it.route == route } ?: Overview
    }
}
