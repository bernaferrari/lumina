package com.lumina.ui.platform

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.ui.components.LuminaChoiceDivider
import com.lumina.ui.components.LuminaChoiceGroup
import com.lumina.ui.components.LuminaChoiceRow
import com.lumina.ui.components.LuminaConnectionDialog
import com.lumina.ui.components.OmarchyButton
import com.lumina.ui.components.OmarchyOutlinedButton
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.components.home.MonoBlock
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.components.home.formatFingerprint
import com.lumina.ui.components.settings.LuminaSwitch

/**
 * Desktop's one sharing control panel. Status comes first, then every way another
 * device can reach this computer, each with its action inline. Nothing is hidden
 * behind disclosures; the notes that matter stay visible but quiet.
 */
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
    fingerprint: String? = null,
    onPairDevice: (() -> Unit)? = null,
    onSetupTailscale: (() -> Unit)? = null,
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
        maxPanelWidth = 480.dp,
        footer = {
            if (running) {
                OmarchyOutlinedButton(onClick = onStartStop, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                    Icon(OmarchyHomeIcons.Power, null, Modifier.size(16.dp))
                    Text(if (busy) "Stopping…" else "Stop sharing", Modifier.padding(start = 8.dp))
                }
            } else {
                OmarchyButton(onClick = onStartStop, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                    Icon(OmarchyHomeIcons.ScreenShare, null, Modifier.size(16.dp))
                    Text(if (busy) "Starting…" else "Start sharing", Modifier.padding(start = 8.dp))
                }
            }
        },
    ) {
        SharingStatus(running)
        SectionLabel("How other devices connect")
        LuminaChoiceGroup {
            val nearbyLocked = busy || running
            Row(
                Modifier.fillMaxWidth().heightIn(min = 60.dp)
                    .toggleable(value = nearbyEnabled, enabled = !nearbyLocked, role = Role.Switch, onValueChange = onNearbyChange)
                    .semantics(mergeDescendants = true) {
                        contentDescription = "Visible nearby"
                        stateDescription = if (nearbyEnabled) "On" else "Off"
                    }
                    .padding(horizontal = 14.dp, vertical = 11.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(OmarchyHomeIcons.Nearby, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                RowText(
                    "Visible nearby",
                    if (running) "$nearbyStatus · Stop sharing to change" else nearbyStatus,
                    Modifier.weight(1f),
                )
                LuminaSwitch(checked = nearbyEnabled, enabled = !nearbyLocked)
            }
            LuminaChoiceDivider()
            RouteRow(
                icon = OmarchyHomeIcons.Signal,
                title = "Tailscale",
                detail = if (running && tailscaleAddress != null) tailscaleAddress else tailscaleStatus,
                monospace = running && tailscaleAddress != null,
            ) {
                if (running && tailscaleAddress != null) {
                    SmallAction("Copy address", onCopyAddress)
                } else if (onSetupTailscale != null) {
                    SmallAction("Set up", onSetupTailscale)
                }
            }
            if (relayStatus != null) {
                LuminaChoiceDivider()
                val showCode = running && connectionCode != null
                RouteRow(
                    icon = OmarchyHomeIcons.Link,
                    title = "Connection code",
                    detail = if (showCode) connectionCode!!.chunked(3).joinToString(" ") else relayStatus,
                    monospace = showCode,
                ) {
                    if (showCode) SmallAction("Copy details", onCopyCode)
                }
            }
        }
        if (onPairDevice != null) {
            LuminaChoiceGroup {
                LuminaChoiceRow(
                    "Pair a device",
                    onPairDevice,
                    icon = OmarchyHomeIcons.Add,
                    detail = if (running) "Create a private invitation for another device" else "Turns on sharing, then creates an invitation",
                    enabled = !busy,
                )
            }
        }
        if (running && fingerprint != null) {
            SectionLabel("This computer’s fingerprint")
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SelectionContainer { MonoBlock(formatFingerprint(fingerprint)) }
                Note("A device connecting for the first time shows this code. If it doesn’t match, don’t trust that connection.")
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Note(accessNote)
            Note(if (continuesInBackground) "Sharing continues after you close Lumina." else "Sharing stops when you quit Lumina.")
            permissionNote?.let { Note(it) }
        }
        error?.let {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Top) {
                Icon(OmarchyHomeIcons.Warning, null, Modifier.padding(top = 1.dp).size(16.dp), tint = MaterialTheme.colorScheme.error)
                Text(it, style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, letterSpacing = 0.sp), color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun SharingStatus(running: Boolean) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(10.dp).background(
                if (running) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                CircleShape,
            ),
        )
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                if (running) "Sharing is on" else "Sharing is off",
                style = MaterialTheme.typography.titleMedium.copy(fontSize = 17.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.sp),
            )
            Text(
                if (running) "Paired devices can connect while you’re signed in." else "Only devices you pair can connect.",
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, letterSpacing = 0.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text.uppercase(),
        Modifier.padding(top = 4.dp),
        style = MaterialTheme.typography.labelSmall.copy(fontFamily = MaterialTheme.typography.bodyMedium.fontFamily, fontSize = 10.sp, letterSpacing = 1.1.sp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun RowText(title: String, detail: String, modifier: Modifier = Modifier, monospace: Boolean = false) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.sp))
        Text(
            detail,
            style = MaterialTheme.typography.bodySmall.copy(
                fontSize = 12.sp,
                letterSpacing = 0.sp,
                fontFamily = MaterialTheme.typography.bodyMedium.fontFamily,
            ),
            color = if (monospace) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun RouteRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    detail: String,
    monospace: Boolean,
    action: @Composable () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
        RowText(title, detail, Modifier.weight(1f), monospace)
        action()
    }
}

@Composable
private fun SmallAction(label: String, onClick: () -> Unit) {
    OmarchyTextButton(onClick = onClick, modifier = Modifier.heightIn(min = 40.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, letterSpacing = 0.sp))
    }
}

@Composable
private fun Note(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 17.sp, letterSpacing = 0.sp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
