package com.lumina.ui.components.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.unit.dp
import com.lumina.ui.components.LuminaExpressiveDialog
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.res.*
import com.lumina.ui.security.TrustedDeviceRemovalPolicy
import com.lumina.ui.viewmodel.HomeSettingsState
import org.jetbrains.compose.resources.stringResource

/** Trusted computers page: the allow-list of hosts this app may connect to. */
@Composable
internal fun SettingsTrustedDevicesPage(
    settings: HomeSettingsState,
    onTrustLastConnectedHost: () -> Unit,
    onRemoveTrustedHost: (String) -> Unit,
) {
    var pendingRemoval by remember { mutableStateOf<String?>(null) }
    val lastHost = settings.lastConnectedHostId?.trim()?.takeIf { it.isNotEmpty() }
    val lastHostIsTrusted = lastHost != null && settings.trustedHosts.any { it.equals(lastHost, ignoreCase = true) }

    pendingRemoval?.let { hostId ->
        LuminaExpressiveDialog(
            visible = true,
            onDismiss = { pendingRemoval = null },
            title = "Remove $hostId?",
            confirmLabel = stringResource(Res.string.remove),
            destructive = true,
            onConfirm = {
                onRemoveTrustedHost(hostId)
                pendingRemoval = null
            },
        ) {
            Text(
                text = TrustedDeviceRemovalPolicy.message(settings.trustedHosts.size),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    SettingsSectionHeader(
        title = "Allowed computers",
        subtitle =
        if (settings.trustedHosts.isEmpty()) {
            "Lumina can connect to any computer. Add computers here to allow only those."
        } else {
            "Lumina connects only to the computers in this list."
        },
    )
    if (settings.trustedHosts.isEmpty()) {
        SettingsGroupItem {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = OmarchyHomeIcons.Computer,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("No limit", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Connect to a computer once, then add it here.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    } else {
        SettingsGroup {
            settings.trustedHosts.forEachIndexed { index, hostId ->
                SettingsGroupItem {
                    Row(
                        modifier = Modifier.padding(start = 16.dp, top = 10.dp, end = 8.dp, bottom = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = OmarchyHomeIcons.Computer,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Text(hostId, style = MaterialTheme.typography.bodyLarge)
                        }
                        OmarchyTextButton(shape = MaterialTheme.shapes.small, onClick = { pendingRemoval = hostId }) {
                            Text(stringResource(Res.string.remove))
                        }
                    }
                }
            }
        }
    }

    when {
        lastHost == null -> Unit
        lastHostIsTrusted ->
            SettingsGroupItem {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = com.lumina.ui.components.home.OmarchyHomeIcons.Check,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = "$lastHost is trusted",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

        else ->
            SettingsActionRow(
                title = "Trust $lastHost",
                description = "Allow this app to connect to this computer.",
                onClick = onTrustLastConnectedHost,
                shape = settingsGroupShape(index = 0, count = 1),
                actionLabel = "Trust",
            )
    }
}
