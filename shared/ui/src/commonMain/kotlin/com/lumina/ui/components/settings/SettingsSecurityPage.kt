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
import com.lumina.ui.viewmodel.HomeSettingsState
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
            title = "Access limits",
            subtitle = "Where viewers may connect from and how long they stay. Takes effect the next time sharing starts.",
        )
        SettingsGroup {
            SettingsTextField(
                value = settings.allowCidrList,
                label = "Allowed IP ranges",
                placeholder = "Any · e.g. 192.168.1.0/24",
                isError = cidrError != null,
                errorText = cidrError.orEmpty(),
                reserveSupportingSpace = true,
                shape = settingsGroupShape(index = 0, count = 3),
                onValueChange = onAllowCidrListChanged,
            )
            SettingsDropdown(
                label = "Session duration",
                selected = settings.maxSessionMinutes,
                options = sessionDurationOptions(),
                shape = settingsGroupShape(index = 1, count = 3),
                onSelected = { minutes ->
                    updateSetting { it.copy(security = it.security.copy(maxSessionMinutes = minutes)) }
                },
            )
            SettingsDropdown(
                label = "Idle timeout",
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
        title = "App lock",
        subtitle = "Protect settings and saved connection details.",
    )
    if (!settings.hasPinSet) {
        SettingsActionRow(
            title = "Set up app lock",
            description = "Create a PIN to protect Lumina on this device.",
            onClick = onSetPinRequested,
            shape = settingsGroupShape(index = 0, count = 1),
        )
    } else {
        SettingsGroup {
            SettingsToggle(
                title = "Require PIN",
                description = "Ask for your PIN when Lumina opens.",
                checked = settings.requirePin,
                onCheckedChange = onRequirePinChanged,
                shape = settingsGroupShape(index = 0, count = 3),
            )
            SettingsActionRow(
                title = "Change PIN",
                description = "Replace the PIN used to unlock Lumina.",
                onClick = onSetPinRequested,
                shape = settingsGroupShape(index = 1, count = 3),
            )
            SettingsToggle(
                title = stringResource(Res.string.settings_biometric),
                description = "Unlock with this device’s biometric check.",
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
        title = "Session privacy",
        subtitle = "Screen, input, and clipboard data are encrypted end to end.",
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
                Text("Encrypted by default", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Connection servers can route a session, but they can’t read it.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    SettingsSectionHeader(
        title = "Host protection",
        subtitle = "Controls available while this computer is being shared.",
    )
    SettingsGroup {
        SettingsToggle(
            title = stringResource(Res.string.settings_quick_corners),
            description = "Tap a screen corner for session controls.",
            checked = settings.hotCorners,
            onCheckedChange = { enabled ->
                updateSetting { it.copy(features = it.features.copy(hotCorners = enabled)) }
            },
            shape = settingsGroupShape(index = 0, count = 2),
        )
        SettingsSegmentedRow(
            title = "After a viewer disconnects",
            description = null,
            options = HostPowerAction.entries.map { action ->
                action to when (action) {
                    HostPowerAction.NONE -> "Nothing"
                    HostPowerAction.LOCK -> "Lock"
                    HostPowerAction.SLEEP -> "Sleep"
                    HostPowerAction.SHUTDOWN -> "Shut down"
                }
            },
            selected = settings.onDisconnectAction,
            onSelected = { action ->
                updateSetting { it.copy(security = it.security.copy(onDisconnectAction = action)) }
            },
        )
    }
}

private fun sessionDurationOptions(): List<Pair<Int, String>> = listOf(
    0 to "Unlimited",
    30 to "30 min",
    60 to "1 hour",
    120 to "2 hours",
    240 to "4 hours",
    480 to "8 hours",
)

private fun idleTimeoutOptions(): List<Pair<Int, String>> = listOf(
    0 to "Unlimited",
    5 to "5 min",
    10 to "10 min",
    15 to "15 min",
    30 to "30 min",
)
