package com.lumina.ui.components.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.LuminaConfig
import com.lumina.eventlog.InteractionLogger
import com.lumina.eventlog.RuntimeHealthRecorder
import com.lumina.ui.res.*
import com.lumina.ui.viewmodel.HomeSettingsState
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject

/** Advanced page: developer tools, diagnostics, TURN credentials, and experimental features. */
@Composable
internal fun SettingsAdvancedPage(
    settings: HomeSettingsState,
    updateSetting: ((LuminaConfig) -> LuminaConfig) -> Unit,
    onExportConfigYaml: () -> Unit,
) {
    if (!settings.developerMode) {
        // Reached by a link while developer mode is off: offer the switch rather than an empty page.
        SettingsToggle(
            title = stringResource(Res.string.settings_dev_mode),
            description = "Show diagnostics, logs, and experimental features.",
            checked = false,
            onCheckedChange = { enabled ->
                updateSetting { it.copy(features = it.features.copy(developerMode = enabled)) }
            },
            shape = settingsGroupShape(index = 0, count = 1),
        )
    }
    if (settings.developerMode) {
        SettingsSectionHeader(
            title = "Diagnostics",
            subtitle = "Local troubleshooting data and configuration.",
        )
        SettingsGroup {
            SettingsToggle(
                title = stringResource(Res.string.settings_save_history),
                description = "Save a local history of connection events.",
                checked = settings.auditLogging,
                onCheckedChange = { enabled ->
                    updateSetting { it.copy(security = it.security.copy(auditLogging = enabled)) }
                },
                shape = settingsGroupShape(index = 0, count = 2),
            )
            SettingsActionRow(
                title = "Copy configuration",
                description = "Copy a YAML snapshot for troubleshooting.",
                onClick = onExportConfigYaml,
                shape = settingsGroupShape(index = 1, count = 2),
                actionLabel = "Copy",
            )
        }
        SettingsGroupItem {
            DeveloperLogPath(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
        }
        SettingsSectionHeader(
            title = stringResource(Res.string.settings_turn_server),
            subtitle = "Optional server credentials, for networks that block direct connections.",
        )
        SettingsGroup {
            SettingsTextField(
                value = settings.turnUrl,
                label = stringResource(Res.string.settings_turn_url),
                placeholder = "e.g. turn:turn.example.com:3478",
                shape = settingsGroupShape(index = 0, count = 3),
                onValueChange = { value ->
                    updateSetting { it.copy(connectivity = it.connectivity.copy(turnUrl = value.trim().ifBlank { null })) }
                },
            )
            SettingsTextField(
                value = settings.turnUsername,
                label = stringResource(Res.string.settings_turn_user),
                shape = settingsGroupShape(index = 1, count = 3),
                onValueChange = { value ->
                    updateSetting { it.copy(connectivity = it.connectivity.copy(turnUsername = value.trim().ifBlank { null })) }
                },
            )
            SettingsTextField(
                value = settings.turnCredential,
                label = stringResource(Res.string.settings_turn_pass),
                shape = settingsGroupShape(index = 2, count = 3),
                onValueChange = { value ->
                    updateSetting { it.copy(connectivity = it.connectivity.copy(turnCredential = value.trim().ifBlank { null })) }
                },
            )
        }
        SettingsSectionHeader(
            title = stringResource(Res.string.settings_experimental),
            subtitle = "Early features that may change.",
        )
        SettingsGroup {
            SettingsToggle(
                title = stringResource(Res.string.settings_collab),
                description = stringResource(Res.string.settings_collab_desc),
                checked = settings.collaboration,
                onCheckedChange = { enabled ->
                    updateSetting { it.copy(features = it.features.copy(collaboration = enabled)) }
                },
                shape = settingsGroupShape(index = 0, count = 3),
            )
            SettingsToggle(
                title = stringResource(Res.string.settings_ai),
                description = stringResource(Res.string.settings_ai_desc),
                checked = settings.aiAssist,
                onCheckedChange = { enabled ->
                    updateSetting { it.copy(features = it.features.copy(aiAssist = enabled)) }
                },
                shape = settingsGroupShape(index = 1, count = 3),
            )
            SettingsToggle(
                title = stringResource(Res.string.settings_printing),
                description = stringResource(Res.string.settings_printing_desc),
                checked = settings.printing,
                onCheckedChange = { enabled ->
                    updateSetting { it.copy(features = it.features.copy(printing = enabled)) }
                },
                shape = settingsGroupShape(index = 2, count = 3),
            )
        }
    }
}

@Composable
private fun DeveloperLogPath(modifier: Modifier = Modifier) {
    val logger: InteractionLogger = koinInject()
    val healthRecorder: RuntimeHealthRecorder = koinInject()
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = "Runtime health: ${healthRecorder.healthFilePath()}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline,
        )
        Text(
            text = "Interaction log: ${logger.logFilePath()}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline,
        )
    }
}
