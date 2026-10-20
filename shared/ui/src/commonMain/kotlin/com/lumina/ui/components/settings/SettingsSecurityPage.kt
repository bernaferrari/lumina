package com.lumina.ui.components.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.HostPowerAction
import com.lumina.domain.model.LuminaConfig
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.platform.supportsHostAccessPolicies
import com.lumina.ui.res.*
import com.lumina.ui.screens.HostAccessPolicyValidation
import com.lumina.ui.text.asString
import com.lumina.ui.viewmodel.HomeSettingsState
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/** Sharing & privacy page: access limits, app lock, and host-side protections. */
@Composable
internal fun SettingsSecurityPage(
    settings: HomeSettingsState,
    updateSetting: ((LuminaConfig) -> LuminaConfig) -> Unit,
    onAllowCidrListChanged: (String) -> Unit,
    onAllowCidrListApplied: () -> Unit,
    onRequirePinChanged: (Boolean) -> Unit,
    onSetPinRequested: () -> Unit,
) {
    val l10nNothing = stringResource(Res.string.settings_nothing)
    val l10nLock = stringResource(Res.string.settings_lock)
    val l10nSleep = stringResource(Res.string.settings_sleep)
    val l10nShutDown = stringResource(Res.string.settings_shut_down)
    if (supportsHostAccessPolicies) {
        val cidrError = HostAccessPolicyValidation.error(settings.allowCidrList)
        // Ranges save themselves once they are valid and typing pauses, like every other
        // setting; there is no separate Apply step to forget.
        val applyRanges by androidx.compose.runtime.rememberUpdatedState(onAllowCidrListApplied)
        androidx.compose.runtime.LaunchedEffect(settings.allowCidrList, cidrError) {
            if (cidrError == null) {
                kotlinx.coroutines.delay(600)
                applyRanges()
            }
        }
        SettingsSectionHeader(
            title = stringResource(Res.string.ui_access_limits_779899),
            subtitle = stringResource(Res.string.ui_where_viewers_may_connect_from_and_how_l_2aaa8f),
        )
        SettingsGroup {
            SettingsTextField(
                value = settings.allowCidrList,
                label = stringResource(Res.string.ui_allowed_ip_ranges_6f00b8),
                placeholder = stringResource(Res.string.ui_any_e_g_192_168_1_0_24_3bad97),
                isError = cidrError != null,
                errorText = cidrError?.asString().orEmpty(),
                reserveSupportingSpace = true,
                shape = settingsGroupShape(index = 0, count = 3),
                onValueChange = onAllowCidrListChanged,
            )
            SettingsDropdown(
                label = stringResource(Res.string.ui_session_duration_f2e552),
                selected = settings.maxSessionMinutes,
                options = sessionDurationOptions(),
                shape = settingsGroupShape(index = 1, count = 3),
                onSelected = { minutes ->
                    updateSetting { it.copy(security = it.security.copy(maxSessionMinutes = minutes)) }
                },
            )
            SettingsDropdown(
                label = stringResource(Res.string.ui_idle_timeout_89a062),
                selected = settings.idleTimeoutMinutes,
                options = idleTimeoutOptions(),
                shape = settingsGroupShape(index = 2, count = 3),
                onSelected = { minutes ->
                    updateSetting { it.copy(security = it.security.copy(idleTimeoutMinutes = minutes)) }
                },
            )
        }
    }

    SettingsSectionHeader(
        title = stringResource(Res.string.ui_app_lock_b0d015),
        subtitle = stringResource(Res.string.ui_protect_settings_and_saved_connection_de_de9114),
    )
    if (!settings.hasPinSet) {
        SettingsActionRow(
            title = stringResource(Res.string.ui_set_up_app_lock_9e06c1),
            description = stringResource(Res.string.ui_create_a_pin_to_protect_lumina_on_this_d_f4a2cc),
            onClick = onSetPinRequested,
            shape = settingsGroupShape(index = 0, count = 1),
        )
    } else {
        SettingsGroup {
            SettingsToggle(
                title = stringResource(Res.string.ui_require_pin_0af311),
                description = stringResource(Res.string.ui_ask_for_your_pin_when_lumina_opens_1c4835),
                checked = settings.requirePin,
                onCheckedChange = onRequirePinChanged,
                shape = settingsGroupShape(index = 0, count = 3),
            )
            SettingsActionRow(
                title = stringResource(Res.string.settings_change_pin),
                description = stringResource(Res.string.ui_replace_the_pin_used_to_unlock_lumina_63550c),
                onClick = onSetPinRequested,
                shape = settingsGroupShape(index = 1, count = 3),
            )
            SettingsToggle(
                title = stringResource(Res.string.settings_biometric),
                description = stringResource(Res.string.ui_unlock_with_this_device_s_biometric_chec_92d1b4),
                checked = settings.biometricUnlock,
                enabled = settings.requirePin,
                onCheckedChange = { enabled ->
                    updateSetting { it.copy(security = it.security.copy(biometricUnlock = enabled)) }
                },
                shape = settingsGroupShape(index = 2, count = 3),
            )
        }
    }

    SettingsSectionHeader(
        title = stringResource(Res.string.ui_session_privacy_58bca2),
        subtitle = stringResource(Res.string.ui_screen_input_and_clipboard_data_are_encr_fb2c96),
    )
    SettingsGroupItem {
        Row(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = OmarchyHomeIcons.Lock,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(stringResource(Res.string.ui_encrypted_by_default_e19c61), style = MaterialTheme.typography.titleSmall)
                Text(
                    stringResource(Res.string.ui_connection_servers_can_route_a_session_but_th_1fbde8),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    SettingsSectionHeader(
        title = stringResource(Res.string.ui_host_protection_762128),
        subtitle = stringResource(Res.string.ui_controls_available_while_this_computer_i_4a4261),
    )
    SettingsGroup {
        SettingsToggle(
            title = stringResource(Res.string.settings_quick_corners),
            description = stringResource(Res.string.ui_tap_a_screen_corner_for_session_controls_ec0fc2),
            checked = settings.hotCorners,
            onCheckedChange = { enabled ->
                updateSetting { it.copy(features = it.features.copy(hotCorners = enabled)) }
            },
            shape = settingsGroupShape(index = 0, count = 2),
        )
        SettingsSegmentedRow(
            title = stringResource(Res.string.ui_after_a_viewer_disconnects_b92e29),
            description = null,
            options = HostPowerAction.entries.map { action ->
                action to when (action) {
                    HostPowerAction.NONE -> l10nNothing
                    HostPowerAction.LOCK -> l10nLock
                    HostPowerAction.SLEEP -> l10nSleep
                    HostPowerAction.SHUTDOWN -> l10nShutDown
                }
            },
            selected = settings.onDisconnectAction,
            onSelected = { action ->
                updateSetting { it.copy(security = it.security.copy(onDisconnectAction = action)) }
            },
        )
    }
}

@Composable
private fun sessionDurationOptions(): List<Pair<Int, String>> = listOf(
    0 to stringResource(Res.string.aui_duration_unlimited),
    30 to minutesLabel(30),
    60 to hoursLabel(1),
    120 to hoursLabel(2),
    240 to hoursLabel(4),
    480 to hoursLabel(8),
)

@Composable
private fun idleTimeoutOptions(): List<Pair<Int, String>> = listOf(
    0 to stringResource(Res.string.aui_duration_unlimited),
    5 to minutesLabel(5),
    10 to minutesLabel(10),
    15 to minutesLabel(15),
    30 to minutesLabel(30),
)

@Composable
private fun minutesLabel(minutes: Int): String = pluralStringResource(Res.plurals.aui_duration_minutes, minutes, minutes)

@Composable
private fun hoursLabel(hours: Int): String = pluralStringResource(Res.plurals.aui_duration_hours, hours, hours)
