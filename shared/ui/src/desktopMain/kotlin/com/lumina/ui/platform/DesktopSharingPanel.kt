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
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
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
 * Desktop's sharing panel. It only shows what can be acted on right now:
 * while sharing is off, one setting and the two ways to begin; while it's on,
 * the addresses you can copy and a way to pair. Notes fold into the status line.
 */
@Composable
internal fun DesktopSharingPanel(
    running: Boolean,
    nearbyEnabled: Boolean,
    tailscaleAddress: String?,
    tailscaleConnected: Boolean = tailscaleAddress != null,
    connectionCode: String?,
    busy: Boolean,
    error: String?,
    permissionNote: String?,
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
    var showFingerprint by remember { mutableStateOf(false) }
    LuminaConnectionDialog(
        title = "Share this computer",
        onDismiss = onDismiss,
        busy = busy,
        maxPanelWidth = 460.dp,
        footer = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (running) {
                    OmarchyTextButton(onClick = onStartStop, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(if (busy) "Stopping…" else "Stop sharing")
                    }
                    if (onPairDevice != null) {
                        OmarchyButton(onClick = onPairDevice, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                            Icon(OmarchyHomeIcons.Add, null, Modifier.size(16.dp))
                            Text("Pair a device", Modifier.padding(start = 8.dp))
                        }
                    }
                } else {
                    if (onPairDevice != null) {
                        OmarchyTextButton(onClick = onPairDevice, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text("Pair a device")
                        }
                    }
                    OmarchyButton(onClick = onStartStop, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                        Icon(OmarchyHomeIcons.ScreenShare, null, Modifier.size(16.dp))
                        Text(if (busy) "Starting…" else "Start sharing", Modifier.padding(start = 8.dp))
                    }
                }
            }
        },
    ) {
        SharingStatus(
            running,
            if (running) {
                listOfNotNull(
                    "Paired devices can connect.",
                    if (nearbyEnabled) "Visible on your network." else null,
                    if (continuesInBackground) "Keeps sharing after you close Lumina." else "Stops when you quit Lumina.",
                ).joinToString(" ")
            } else {
                "No one can connect right now."
            },
        )
        if (!running) {
            LuminaChoiceGroup {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 60.dp)
                        .toggleable(value = nearbyEnabled, enabled = !busy, role = Role.Switch, onValueChange = onNearbyChange)
                        .semantics(mergeDescendants = true) {
                            contentDescription = "Visible nearby"
                            stateDescription = if (nearbyEnabled) "On" else "Off"
                        }
                        .padding(horizontal = 14.dp, vertical = 11.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RowText("Visible nearby", "Devices on your network can find it. They still need to pair.", Modifier.weight(1f))
                    LuminaSwitch(checked = nearbyEnabled, enabled = !busy)
                }
            }
            if (tailscaleConnected) {
                // Status, not a control: good to know before starting, nothing to do here.
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                    Icon(OmarchyHomeIcons.Signal, null, Modifier.padding(top = 1.dp).size(14.dp), tint = MaterialTheme.colorScheme.primary)
                    Note("Tailscale is connected, so paired devices can reach this computer from anywhere.")
                }
            }
            permissionNote?.let { Note(it) }
        } else {
            // Only addresses someone can use; routes that aren't set up stay out of the way.
            val showCode = connectionCode != null
            if (tailscaleAddress != null || showCode) {
                LuminaChoiceGroup {
                    if (tailscaleAddress != null) {
                        RouteRow(OmarchyHomeIcons.Signal, "Tailscale address", tailscaleAddress) { SmallAction("Copy", onCopyAddress) }
                    }
                    if (tailscaleAddress != null && showCode) LuminaChoiceDivider()
                    if (showCode) {
                        RouteRow(OmarchyHomeIcons.Link, "Connection code", connectionCode!!.chunked(3).joinToString(" ")) { SmallAction("Copy", onCopyCode) }
                    }
                }
            }
            if (tailscaleAddress == null && onSetupTailscale != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Note("To connect from outside this network,", Modifier.weight(1f, fill = false))
                    SmallAction("set up Tailscale", onSetupTailscale)
                }
            }
            if (fingerprint != null) {
                if (showFingerprint) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Note("A device connecting for the first time shows this code. If it doesn’t match, don’t continue.")
                        SelectionContainer { MonoBlock(formatFingerprint(fingerprint)) }
                    }
                } else {
                    SmallAction("Show security code") { showFingerprint = true }
                }
            }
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
private fun SharingStatus(running: Boolean, detail: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
        Box(
            Modifier.padding(top = 7.dp).size(10.dp).background(
                if (running) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                CircleShape,
            ),
        )
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                if (running) "Sharing is on" else "Sharing is off",
                style = MaterialTheme.typography.titleMedium.copy(fontSize = 17.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.sp),
            )
            Text(
                detail,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 19.sp, letterSpacing = 0.sp),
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
    action: @Composable () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
        RowText(title, detail, Modifier.weight(1f), monospace = true)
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
private fun Note(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier,
        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 17.sp, letterSpacing = 0.sp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
