package com.lumina.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

internal enum class SettingsPage(val route: String, val title: StringResource, val summary: StringResource, val icon: ImageVector) {
    Overview(
        route = "overview",
        title = Res.string.settings_title,
        summary = Res.string.settings_overview_summary,
        icon = OmarchyHomeIcons.Sliders,
    ),
    Streaming(
        route = "streaming",
        title = Res.string.ux_picture_sound,
        summary = Res.string.settings_streaming_summary,
        icon = OmarchyHomeIcons.Monitor,
    ),
    Network(
        route = "network",
        title = Res.string.ux_connections,
        summary = Res.string.settings_network_summary,
        icon = OmarchyHomeIcons.Signal,
    ),
    Security(
        route = "security",
        title = Res.string.ux_sharing_privacy,
        summary = Res.string.settings_security_summary,
        icon = OmarchyHomeIcons.Lock,
    ),
    TrustedDevices(
        route = "trusted-devices",
        title = Res.string.settings_trusteddevices_title,
        summary = Res.string.settings_trusteddevices_summary,
        icon = OmarchyHomeIcons.Shield,
    ),
    App(
        route = "app",
        title = Res.string.settings_appearance,
        summary = Res.string.settings_app_summary,
        icon = OmarchyHomeIcons.Theme,
    ),
    Advanced(
        route = "advanced",
        title = Res.string.settings_advanced_title,
        summary = Res.string.settings_advanced_summary,
        icon = OmarchyHomeIcons.Sliders,
    ),
    Updates(
        route = "updates",
        title = Res.string.settings_updates_title,
        summary = Res.string.settings_updates_summary,
        icon = OmarchyHomeIcons.Refresh,
    ),
    ;

    companion object {
        fun fromRoute(route: String?): SettingsPage = entries.firstOrNull { it.route == route } ?: Overview
    }
}

@Composable
internal fun SettingsPage.localizedTitle() = stringResource(title)

@Composable
internal fun SettingsPage.localizedSummary() = stringResource(summary)
