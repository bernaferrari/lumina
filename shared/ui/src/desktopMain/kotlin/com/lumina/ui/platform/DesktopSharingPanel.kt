package com.lumina.ui.platform

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.ui.components.LuminaChoiceDivider
import com.lumina.ui.components.LuminaChoiceGroup
import com.lumina.ui.components.LuminaConnectionDialog
import com.lumina.ui.components.OmarchyButton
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
    connectionPassword: String? = null,
    error: String?,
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
        SharingStatus(running)
        // The ID is what people read to each other, AnyDesk-style, so it leads.
        if (running && connectionCode != null) {
            LuminaIdHero(
                id = connectionCode.filterNot(Char::isWhitespace).chunked(3).joinToString(" "),
                password = connectionPassword,
                onCopy = onCopyCode,
            )
        }
        // Short labels and values, like a settings list: no sentences to read.
        LuminaChoiceGroup {
            if (!running) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 52.dp)
                        .toggleable(value = nearbyEnabled, enabled = !busy, role = Role.Switch, onValueChange = onNearbyChange)
                        .semantics(mergeDescendants = true) {
                            contentDescription = "Visible nearby"
                            stateDescription = if (nearbyEnabled) "On" else "Off"
                        }
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RowLabel("Visible nearby", Modifier.weight(1f))
                    LuminaSwitch(checked = nearbyEnabled, enabled = !busy)
                }
            } else {
                ValueRow("Visible nearby", if (nearbyEnabled) "On" else "Off")
            }
            LuminaChoiceDivider()
            when {
                running && tailscaleAddress != null -> ValueRow("Tailscale", tailscaleAddress, mono = true) {
                    SmallAction("Copy", onCopyAddress)
                }
                tailscaleConnected -> ValueRow("Tailscale", "Connected")
                onSetupTailscale != null -> ValueRow("Tailscale", "Off") { SmallAction("Set up", onSetupTailscale) }
                else -> ValueRow("Tailscale", "Off")
            }
        }
        if (running && fingerprint != null) {
            if (showFingerprint) {
                SelectionContainer { MonoBlock(formatFingerprint(fingerprint)) }
                Note("Devices connecting for the first time show this code. It should match.")
            } else {
                com.lumina.ui.components.settings.SettingsDisclosure("Show security code", expanded = false) { showFingerprint = true }
            }
        }
        error?.let {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Top) {
                Icon(OmarchyHomeIcons.Warning, null, Modifier.padding(top = 1.dp).size(16.dp), tint = MaterialTheme.colorScheme.error)
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, letterSpacing = 0.sp),
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun LuminaIdHero(id: String, password: String?, onCopy: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.08f))
            .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f))
            .padding(start = 16.dp, top = 14.dp, end = 6.dp, bottom = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                SectionLabel("Lumina ID")
                SelectionContainer {
                    Text(
                        id,
                        fontFamily = MaterialTheme.typography.bodyMedium.fontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 30.sp,
                        letterSpacing = 1.sp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            SmallAction("Copy", onCopy)
        }
        if (password != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                SectionLabel("Password")
                SelectionContainer {
                    Text(
                        password,
                        fontFamily = MaterialTheme.typography.bodyMedium.fontFamily,
                        fontSize = 15.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
        Note("Type this ID in Add computer on the other device.")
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
        Text(
            if (running) "Sharing is on" else "Sharing is off",
            style = MaterialTheme.typography.titleMedium.copy(fontSize = 17.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.sp),
        )
    }
}

@Composable
private fun RowLabel(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, letterSpacing = 0.sp))
}

/** A label on the left, its value on the right, and an optional action after it. */
@Composable
private fun ValueRow(label: String, value: String, mono: Boolean = false, action: (@Composable () -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(start = 14.dp, end = if (action != null) 4.dp else 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        RowLabel(label, Modifier.weight(1f))
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp, letterSpacing = 0.sp),
            color = if (mono) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
        action?.invoke()
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text.uppercase(),
        style = MaterialTheme.typography.labelSmall.copy(
            fontFamily = MaterialTheme.typography.bodyMedium.fontFamily,
            fontSize = 10.sp,
            letterSpacing = 1.1.sp,
        ),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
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
