package com.lumina.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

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

    val titleResource: StringResource get() = when (this) {
        Overview -> Res.string.settings_title
        Streaming -> Res.string.ux_picture_sound
        Network -> Res.string.ux_connections
        Security -> Res.string.ux_sharing_privacy
        TrustedDevices -> Res.string.settings_trusteddevices_title
        App -> Res.string.settings_appearance
        Advanced -> Res.string.settings_advanced_title
        Updates -> Res.string.settings_updates_title
    }

    val summaryResource: StringResource get() = when (this) {
        Overview -> Res.string.settings_overview_summary
        Streaming -> Res.string.settings_streaming_summary
        Network -> Res.string.settings_network_summary
        Security -> Res.string.settings_security_summary
        TrustedDevices -> Res.string.settings_trusteddevices_summary
        App -> Res.string.settings_app_summary
        Advanced -> Res.string.settings_advanced_summary
        Updates -> Res.string.settings_updates_summary
    }

    companion object {
        fun fromRoute(route: String?): SettingsPage = entries.firstOrNull { it.route == route } ?: Overview
    }
}

@Composable
internal fun SettingsPage.localizedTitle() = stringResource(titleResource)

@Composable
internal fun SettingsPage.localizedSummary() = stringResource(summaryResource)
