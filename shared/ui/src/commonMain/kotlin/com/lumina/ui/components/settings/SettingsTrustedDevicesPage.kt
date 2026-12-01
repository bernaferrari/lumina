package com.lumina.ui.components.settings

import com.lumina.ui.theme.LuminaIconSize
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
    onTrustHost: (String) -> Unit,
    savedComputers: Map<String, String> = hostNames,
    onRemoveTrustedHost: (String) -> Unit,
) {
    val l10nRemove = stringResource(Res.string.screens_remove)
    val l10nOnlyTheseComputers = stringResource(Res.string.settings_only_these_computers)
    val l10nAnyComputer = stringResource(Res.string.settings_any_computer)
    val l10nLuminaRefusesToConnect = stringResource(Res.string.settings_lumina_refuses_to_connect_to_computers)
    val l10nLuminaConnectsToAny = stringResource(Res.string.settings_lumina_connects_to_any_computer_you)
    var pendingRemoval by remember { mutableStateOf<String?>(null) }
    val lastHost = settings.lastConnectedHostId?.trim()?.takeIf { it.isNotEmpty() }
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
                            modifier = Modifier.size(LuminaIconSize.Medium),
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

    val candidates = savedComputers.filterKeys { id -> settings.trustedHosts.none { it.equals(id, ignoreCase = true) } }
    if (candidates.isEmpty()) {
        SettingsInfoRow(
            icon = OmarchyHomeIcons.Computer,
            title = stringResource(
                if (savedComputers.isEmpty()) Res.string.settings_no_saved_computers else Res.string.review_all_saved_computers_allowed,
            ),
            description = if (savedComputers.isEmpty()) stringResource(Res.string.review_save_computer_first) else null,
        )
        return
    }
    var choosingComputer by remember { mutableStateOf(false) }
    SettingsActionRow(
        title = stringResource(Res.string.review_allow_saved_computer),
        description = stringResource(Res.string.review_allow_saved_computer_help),
        onClick = { choosingComputer = true },
    )
    if (choosingComputer) {
        com.lumina.ui.components.LuminaConnectionDialog(
            title = stringResource(Res.string.review_allow_saved_computer),
            onDismiss = { choosingComputer = false },
        ) {
            candidates.entries.sortedBy { it.value.lowercase() }.forEach { (id, name) ->
                SettingsActionRow(title = name, description = id, onClick = {
                    onTrustHost(id)
                    choosingComputer = false
                })
            }
        }
    }
}
