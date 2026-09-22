package com.luminaflex.ui.platform

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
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
    onDismiss: () -> Unit,
    onNearbyChange: (Boolean) -> Unit,
    onCopyAddress: () -> Unit,
    onCopyCode: () -> Unit,
    onStartStop: () -> Unit,
) {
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
        Text(
            if (running) "Sharing is on" else "Sharing is off",
            style = MaterialTheme.typography.titleLarge,
            color = if (running) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
        )
        SharingRoute("Nearby devices", nearbyStatus) {
            Switch(
                checked = nearbyEnabled,
                onCheckedChange = onNearbyChange,
                enabled = !busy && !running,
                modifier = Modifier.semantics { contentDescription = "Nearby devices" },
            )
        }
        if (running) {
            Text("Stop sharing to change nearby visibility.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        SharingRoute("Tailscale", tailscaleStatus) {
            if (tailscaleAddress != null) {
                OmarchyTextButton(onClick = onCopyAddress) { Text("Copy address") }
            }
        }
        if (relayStatus != null) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            SharingRoute("Connection code", relayStatus) {
                if (connectionCode != null) {
                    OmarchyTextButton(onClick = onCopyCode) { Text("Copy details") }
                }
            }
            if (connectionCode != null) {
                Text(connectionCode, style = MaterialTheme.typography.titleLarge, fontFamily = FontFamily.Monospace)
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Text(accessNote, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (running && onPairDevice != null) {
            OmarchyTextButton(onClick = onPairDevice) { Text("Pair a device") }
        }
        Text(if (continuesInBackground) "Sharing continues when you close LuminaFlex." else "Sharing stops when you quit LuminaFlex.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (permissionNote != null && !running) {
            Text(permissionNote, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
