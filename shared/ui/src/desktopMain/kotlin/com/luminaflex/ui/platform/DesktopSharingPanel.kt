package com.luminaflex.ui.platform

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material3.Icon
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.luminaflex.ui.components.LuminaConnectionDialog
import com.luminaflex.ui.components.OmarchyButton
import com.luminaflex.ui.components.OmarchyTextButton

/** Desktop uses one persistent control panel; mobile keeps its OS permission onboarding. */
@Composable
internal fun DesktopSharingPanel(
    running: Boolean,
    nearbyEnabled: Boolean,
    nearbyStatus: String,
    tailscaleStatus: String,
    tailscaleAddress: String?,
    connectionCode: String?,
    relayStatus: String?,
    busy: Boolean,
    error: String?,
    permissionNote: String?,
    accessNote: String,
    continuesInBackground: Boolean = false,
    onPairDevice: (() -> Unit)? = null,
    onSetupTailscale: (() -> Unit)? = null,
    onDismiss: () -> Unit,
    onNearbyChange: (Boolean) -> Unit,
    onCopyAddress: () -> Unit,
    onCopyCode: () -> Unit,
    onStartStop: () -> Unit,
) {
    var optionsExpanded by remember { mutableStateOf(false) }
    var detailsExpanded by remember { mutableStateOf(false) }
    LuminaConnectionDialog(
        title = "Share this computer",
        onDismiss = onDismiss,
        busy = busy,
        footer = {
            OmarchyButton(onClick = onStartStop, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Text(if (busy) "Please wait…" else if (running) "Stop sharing" else "Start sharing")
            }
        },
    ) {
        if (running) {
            Text("Sharing", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
            Text(nearbyStatus, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (tailscaleAddress != null) {
                SharingRoute("Tailscale", tailscaleAddress) {
                    OmarchyTextButton(onClick = onCopyAddress) { Text("Copy address") }
                }
            }
            if (relayStatus != null && connectionCode != null) {
                SharingRoute("Connection code", connectionCode) {
                    OmarchyTextButton(onClick = onCopyCode) { Text("Copy details") }
                }
            }
            if (onPairDevice != null) {
                OmarchyTextButton(onClick = onPairDevice) { Text("Pair a device") }
            }
        } else {
            Text("Only paired devices can connect.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Disclosure("Connection options", optionsExpanded) { optionsExpanded = !optionsExpanded }
        if (optionsExpanded) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Findable on local network", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(
                    checked = nearbyEnabled, onCheckedChange = onNearbyChange,
                    enabled = !busy && !running,
                    modifier = Modifier.semantics { contentDescription = "Findable on local network" },
                )
            }
            if (running) Text("Stop sharing to change this option.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (!running || tailscaleAddress == null) {
                SharingRoute("Tailscale", if (tailscaleAddress != null) "Connected" else tailscaleStatus) {
                    if (onSetupTailscale != null) {
                        OmarchyTextButton(onClick = onSetupTailscale) { Text("Set up Tailscale") }
                    }
                }
            }
            if (!running && relayStatus != null) {
                SharingRoute("Connection code", relayStatus) {}
            }
        }
        Disclosure("Details", detailsExpanded) { detailsExpanded = !detailsExpanded }
        if (detailsExpanded) {
            Text(accessNote, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(if (continuesInBackground) "Sharing continues when you close LuminaFlex." else "Sharing stops when you quit LuminaFlex.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (permissionNote != null) {
                Text(permissionNote, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        error?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
    }
}

@Composable
private fun SharingRoute(title: String, status: String, action: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        action()
    }
}

@Composable
private fun Disclosure(title: String, expanded: Boolean, onClick: () -> Unit) {
    OmarchyTextButton(onClick = onClick, modifier = Modifier.fillMaxWidth().semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
        Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, contentDescription = null)
    }
}
