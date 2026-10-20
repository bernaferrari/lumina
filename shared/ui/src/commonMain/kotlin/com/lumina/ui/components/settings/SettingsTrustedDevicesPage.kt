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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lumina.ui.components.LuminaExpressiveDialog
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.res.*
import com.lumina.ui.security.TrustedDeviceRemovalPolicy
import com.lumina.ui.text.fill
import com.lumina.ui.viewmodel.HomeSettingsState
import org.jetbrains.compose.resources.stringResource

/** Allowed computers: an optional allow-list. Empty means Lumina connects to any computer you add. */
@Composable
internal fun SettingsTrustedDevicesPage(
    settings: HomeSettingsState,
    hostNames: Map<String, String> = emptyMap(),
    onTrustLastConnectedHost: () -> Unit,
    onRemoveTrustedHost: (String) -> Unit,
) {
    val l10nRemove = stringResource(Res.string.settings_remove_2)
    val l10nOnlyTheseComputers = stringResource(Res.string.settings_only_these_computers)
    val l10nAnyComputer = stringResource(Res.string.settings_any_computer)
    val l10nLuminaRefusesToConnect = stringResource(Res.string.settings_lumina_refuses_to_connect_to_computers)
    val l10nLuminaConnectsToAny = stringResource(Res.string.settings_lumina_connects_to_any_computer_you)
    val l10nAllow = stringResource(Res.string.settings_allow)
    val l10nTheComputerYouConnected = stringResource(Res.string.settings_the_computer_you_connected_to_last)
    val l10nTheComputerYouConnected2 = stringResource(Res.string.settings_the_computer_you_connected_to_last_2)
    val l10nAllow2 = stringResource(Res.string.settings_allow_2)
    var pendingRemoval by remember { mutableStateOf<String?>(null) }
    val lastHost = settings.lastConnectedHostId?.trim()?.takeIf { it.isNotEmpty() }
    val lastHostIsTrusted = lastHost != null && settings.trustedHosts.any { it.equals(lastHost, ignoreCase = true) }
    fun nameOf(hostId: String) = hostNames[hostId]
        ?: settings.lastConnectedHostName?.takeIf { hostId.equals(lastHost, ignoreCase = true) }
        ?: hostId

    pendingRemoval?.let { hostId ->
        LuminaExpressiveDialog(
            visible = true,
            onDismiss = { pendingRemoval = null },
            title = l10nRemove.fill(nameOf(hostId)),
            confirmLabel = stringResource(Res.string.remove),
            destructive = true,
            onConfirm = {
                onRemoveTrustedHost(hostId)
                pendingRemoval = null
            },
        ) {
            Text(
                text = stringResource(TrustedDeviceRemovalPolicy.message(settings.trustedHosts.size)),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    val restricted = settings.trustedHosts.isNotEmpty()
    SettingsSectionHeader(
        title = if (restricted) l10nOnlyTheseComputers else l10nAnyComputer,
        subtitle = if (restricted) {
            l10nLuminaRefusesToConnect
        } else {
            l10nLuminaConnectsToAny
        },
    )
    if (restricted) {
        SettingsGroup {
            settings.trustedHosts.forEachIndexed { index, hostId ->
                SettingsGroupItem(shape = settingsGroupShape(index, settings.trustedHosts.size)) {
                    Row(
                        modifier = Modifier.padding(start = 16.dp, top = 10.dp, end = 8.dp, bottom = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = OmarchyHomeIcons.Computer,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(nameOf(hostId), style = MaterialTheme.typography.titleSmall)
                            if (nameOf(hostId) != hostId) {
                                Text(
                                    hostId,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        OmarchyTextButton(shape = MaterialTheme.shapes.small, onClick = { pendingRemoval = hostId }) {
                            Text(stringResource(Res.string.remove))
                        }
                    }
                }
            }
        }
    }

    if (lastHost != null && !lastHostIsTrusted) {
        SettingsActionRow(
            title = l10nAllow.fill(nameOf(lastHost)),
            description = if (restricted) {
                l10nTheComputerYouConnected
            } else {
                l10nTheComputerYouConnected2
            },
            onClick = onTrustLastConnectedHost,
            shape = settingsGroupShape(index = 0, count = 1),
            actionLabel = l10nAllow2,
        )
    } else if (lastHost == null && !restricted) {
        SettingsGroupItem {
            SettingsRowText(
                title = stringResource(Res.string.ui_nothing_to_allow_yet_b4ec74),
                description = stringResource(Res.string.ui_connect_to_a_computer_once_then_come_bac_37eb34),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }
    }
}
