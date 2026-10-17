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
import com.lumina.ui.text.fill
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
    val l10nCopy = stringResource(Res.string.settings_copy)
    if (!settings.developerMode) {
        // Reached by a link while developer mode is off: offer the switch rather than an empty page.
        SettingsToggle(
            title = stringResource(Res.string.settings_dev_mode),
            description = stringResource(Res.string.ui_show_diagnostics_logs_and_experimental_f_5a5157),
            checked = false,
            onCheckedChange = { enabled ->
                updateSetting { it.copy(features = it.features.copy(developerMode = enabled)) }
            },
            shape = settingsGroupShape(index = 0, count = 1),
        )
    }
    if (settings.developerMode) {
        SettingsSectionHeader(
            title = stringResource(Res.string.ui_diagnostics_268f14),
            subtitle = stringResource(Res.string.ui_local_troubleshooting_data_and_configura_2373ed),
        )
        SettingsGroup {
            SettingsToggle(
                title = stringResource(Res.string.settings_save_history),
                description = stringResource(Res.string.ui_save_a_local_history_of_connection_event_7cc1b0),
                checked = settings.auditLogging,
                onCheckedChange = { enabled ->
                    updateSetting { it.copy(security = it.security.copy(auditLogging = enabled)) }
                },
                shape = settingsGroupShape(index = 0, count = 2),
            )
            SettingsActionRow(
                title = stringResource(Res.string.ui_copy_configuration_6bb07d),
                description = stringResource(Res.string.ui_copy_a_yaml_snapshot_for_troubleshooting_a1f6bc),
                onClick = onExportConfigYaml,
                shape = settingsGroupShape(index = 1, count = 2),
                actionLabel = l10nCopy,
            )
        }
        SettingsGroupItem {
            DeveloperLogPath(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
        }
        SettingsSectionHeader(
            title = stringResource(Res.string.settings_turn_server),
            subtitle = stringResource(Res.string.ui_optional_server_credentials_for_networks_c1839c),
        )
        SettingsGroup {
            SettingsTextField(
                value = settings.turnUrl,
                label = stringResource(Res.string.settings_turn_url),
                placeholder = stringResource(Res.string.ui_e_g_turn_turn_example_com_3478_a9a8dd),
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
            subtitle = stringResource(Res.string.ui_early_features_that_may_change_5dc4cf),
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
    val l10nRuntimeHealth = stringResource(Res.string.settings_runtime_health)
    val l10nInteractionLog = stringResource(Res.string.settings_interaction_log)
    val logger: InteractionLogger = koinInject()
    val healthRecorder: RuntimeHealthRecorder = koinInject()
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = l10nRuntimeHealth.fill(healthRecorder.healthFilePath()),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline,
        )
        Text(
            text = l10nInteractionLog.fill(logger.logFilePath()),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline,
        )
    }
}
