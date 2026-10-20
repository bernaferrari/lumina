package com.lumina.ui.components.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.domain.model.LuminaConfig
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.platform.supportsMdnsDiscovery
import com.lumina.ui.res.*
import com.lumina.ui.screens.SettingsPage
import com.lumina.ui.screens.localizedSummary
import com.lumina.ui.screens.localizedTitle
import com.lumina.ui.viewmodel.HomeSettingsState
import org.jetbrains.compose.resources.stringResource

/** Settings landing page: the directory of destination pages plus the open-behavior switches. */
@Composable
internal fun SettingsOverviewPage(
    settings: HomeSettingsState,
    onPageChanged: (SettingsPage) -> Unit,
    onOpenSavedComputers: (() -> Unit)?,
    onAutoFindDevicesChanged: (Boolean) -> Unit,
    updateSetting: ((LuminaConfig) -> LuminaConfig) -> Unit,
) {
    val l10nDeveloperToolsAreListed = stringResource(Res.string.settings_developer_tools_are_listed_above)
    val l10nShowDiagnosticsLogsAnd = stringResource(Res.string.settings_show_diagnostics_logs_and_experimental_features)
    SettingsDirectory(
        onOpenPage = onPageChanged,
        onOpenSavedComputers = onOpenSavedComputers,
        developerMode = settings.developerMode,
    )
    SettingsSectionHeader(
        title = stringResource(Res.string.ui_when_lumina_opens_01d5e0),
        subtitle = null,
    )
    SettingsGroup {
        SettingsToggle(
            title = stringResource(Res.string.settings_auto_find),
            description =
            if (supportsMdnsDiscovery) {
                stringResource(Res.string.settings_auto_find_desc)
            } else {
                stringResource(Res.string.settings_auto_find_soon)
            },
            checked = settings.autoFindDevices,
            enabled = supportsMdnsDiscovery,
            onCheckedChange = onAutoFindDevicesChanged,
            shape = settingsGroupShape(index = 0, count = 2),
        )
        SettingsToggle(
            title = stringResource(Res.string.settings_auto_connect),
            description = autoConnectDescription(settings),
            checked = settings.autoConnectEnabled,
            enabled = settings.lastConnectedHostName != null,
            onCheckedChange = { enabled ->
                updateSetting { it.copy(app = it.app.copy(autoConnectEnabled = enabled)) }
            },
            shape = settingsGroupShape(index = 1, count = 2),
        )
    }
    // Developer tools stay out of the directory until someone asks for them.
    SettingsSectionHeader(title = stringResource(Res.string.ui_troubleshooting_c3af07), subtitle = null)
    SettingsToggle(
        title = stringResource(Res.string.settings_dev_mode),
        description = if (settings.developerMode) {
            l10nDeveloperToolsAreListed
        } else {
            l10nShowDiagnosticsLogsAnd
        },
        checked = settings.developerMode,
        onCheckedChange = { enabled ->
            updateSetting { it.copy(features = it.features.copy(developerMode = enabled)) }
        },
        shape = settingsGroupShape(index = 0, count = 1),
    )
}

@Composable
private fun SettingsDirectory(onOpenPage: (SettingsPage) -> Unit, onOpenSavedComputers: (() -> Unit)?, developerMode: Boolean) {
    val l10nAddressesNamesAndColors = stringResource(Res.string.settings_addresses_names_and_colors)
    val destinations = listOfNotNull(
        SettingsPage.App,
        SettingsPage.Network,
        SettingsPage.Streaming,
        SettingsPage.Security,
        SettingsPage.TrustedDevices,
        SettingsPage.Updates.takeIf { com.lumina.ui.platform.supportsAppUpdates },
        SettingsPage.Advanced.takeIf { developerMode },
    )
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(4.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.5f))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f), RoundedCornerShape(4.dp)),
    ) {
        if (onOpenSavedComputers != null) {
            SettingsDestinationRow(
                icon = OmarchyHomeIcons.Computer,
                title = stringResource(Res.string.ui_saved_computers_206ac1),
                summary = l10nAddressesNamesAndColors,
                onClick = onOpenSavedComputers,
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        }
        destinations.forEachIndexed { index, destination ->
            if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            SettingsDestinationRow(
                icon = destination.icon,
                title = destination.localizedTitle(),
                summary = destination.localizedSummary(),
                onClick = { onOpenPage(destination) },
            )
        }
    }
}

@Composable
private fun SettingsDestinationRow(icon: ImageVector, title: String, summary: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).clickable(role = Role.Button, onClick = onClick)
            .padding(start = 16.dp, top = 12.dp, end = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.sp),
            )
            Text(
                summary,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, letterSpacing = 0.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Icon(
            OmarchyHomeIcons.Forward,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun autoConnectDescription(settings: HomeSettingsState): String {
    val host = settings.lastConnectedHostName
    return when {
        host != null -> stringResource(Res.string.aui_auto_connect_reconnects_to, host)
        else -> stringResource(Res.string.aui_auto_connect_needs_first_connection)
    }
}
