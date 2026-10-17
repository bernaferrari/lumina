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
import com.lumina.ui.res.Res
import com.lumina.ui.res.platform_connected
import com.lumina.ui.res.platform_copy
import com.lumina.ui.res.platform_devices_connecting_for_the_first_time
import com.lumina.ui.res.platform_lumina_id
import com.lumina.ui.res.platform_off
import com.lumina.ui.res.platform_on
import com.lumina.ui.res.platform_pair_a_device
import com.lumina.ui.res.platform_password
import com.lumina.ui.res.platform_set_up
import com.lumina.ui.res.platform_share_this_computer
import com.lumina.ui.res.platform_sharing_is_off
import com.lumina.ui.res.platform_sharing_is_on
import com.lumina.ui.res.platform_show_security_code
import com.lumina.ui.res.platform_start_sharing_2
import com.lumina.ui.res.platform_starting
import com.lumina.ui.res.platform_stop_sharing
import com.lumina.ui.res.platform_stopping
import com.lumina.ui.res.platform_tailscale
import com.lumina.ui.res.platform_type_this_id_in_add_computer
import com.lumina.ui.res.platform_visible_nearby
import org.jetbrains.compose.resources.stringResource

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
    val l10nShareThisComputer = stringResource(Res.string.platform_share_this_computer)
    val l10nStopping = stringResource(Res.string.platform_stopping)
    val l10nStopSharing = stringResource(Res.string.platform_stop_sharing)
    val l10nPairADevice = stringResource(Res.string.platform_pair_a_device)
    val l10nStarting = stringResource(Res.string.platform_starting)
    val l10nStartSharing = stringResource(Res.string.platform_start_sharing_2)
    val l10nVisibleNearby = stringResource(Res.string.platform_visible_nearby)
    val l10nOn = stringResource(Res.string.platform_on)
    val l10nOff = stringResource(Res.string.platform_off)
    val l10nTailscale = stringResource(Res.string.platform_tailscale)
    val l10nCopy = stringResource(Res.string.platform_copy)
    val l10nConnected = stringResource(Res.string.platform_connected)
    val l10nSetUp = stringResource(Res.string.platform_set_up)
    val l10nDevicesConnectingForThe = stringResource(Res.string.platform_devices_connecting_for_the_first_time)
    val l10nShowSecurityCode = stringResource(Res.string.platform_show_security_code)
    var showFingerprint by remember { mutableStateOf(false) }
    LuminaConnectionDialog(
        title = l10nShareThisComputer,
        onDismiss = onDismiss,
        busy = busy,
        maxPanelWidth = 460.dp,
        footer = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (running) {
                    OmarchyTextButton(onClick = onStartStop, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(if (busy) l10nStopping else l10nStopSharing)
                    }
                    if (onPairDevice != null) {
                        OmarchyButton(onClick = onPairDevice, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                            Icon(OmarchyHomeIcons.Add, null, Modifier.size(16.dp))
                            Text(l10nPairADevice, Modifier.padding(start = 8.dp))
                        }
                    }
                } else {
                    if (onPairDevice != null) {
                        OmarchyTextButton(onClick = onPairDevice, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(l10nPairADevice)
                        }
                    }
                    OmarchyButton(onClick = onStartStop, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                        Icon(OmarchyHomeIcons.ScreenShare, null, Modifier.size(16.dp))
                        Text(if (busy) l10nStarting else l10nStartSharing, Modifier.padding(start = 8.dp))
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
                            contentDescription = l10nVisibleNearby
                            stateDescription = if (nearbyEnabled) l10nOn else l10nOff
                        }
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RowLabel(l10nVisibleNearby, Modifier.weight(1f))
                    LuminaSwitch(checked = nearbyEnabled, enabled = !busy)
                }
            } else {
                ValueRow(l10nVisibleNearby, if (nearbyEnabled) l10nOn else l10nOff)
            }
            LuminaChoiceDivider()
            when {
                running && tailscaleAddress != null -> ValueRow(l10nTailscale, tailscaleAddress, mono = true) {
                    SmallAction(l10nCopy, onCopyAddress)
                }
                tailscaleConnected -> ValueRow(l10nTailscale, l10nConnected)
                onSetupTailscale != null -> ValueRow(l10nTailscale, l10nOff) { SmallAction(l10nSetUp, onSetupTailscale) }
                else -> ValueRow(l10nTailscale, l10nOff)
            }
        }
        if (running && fingerprint != null) {
            if (showFingerprint) {
                SelectionContainer { MonoBlock(formatFingerprint(fingerprint)) }
                Note(l10nDevicesConnectingForThe)
            } else {
                com.lumina.ui.components.settings.SettingsDisclosure(l10nShowSecurityCode, expanded = false) { showFingerprint = true }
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
    val l10nLuminaId = stringResource(Res.string.platform_lumina_id)
    val l10nCopy = stringResource(Res.string.platform_copy)
    val l10nPassword = stringResource(Res.string.platform_password)
    val l10nTypeThisIdIn = stringResource(Res.string.platform_type_this_id_in_add_computer)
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
                SectionLabel(l10nLuminaId)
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
            SmallAction(l10nCopy, onCopy)
        }
        if (password != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                SectionLabel(l10nPassword)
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
        Note(l10nTypeThisIdIn)
    }
}

@Composable
private fun SharingStatus(running: Boolean) {
    val l10nSharingIsOn = stringResource(Res.string.platform_sharing_is_on)
    val l10nSharingIsOff = stringResource(Res.string.platform_sharing_is_off)
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(10.dp).background(
                if (running) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                CircleShape,
            ),
        )
        Text(
            if (running) l10nSharingIsOn else l10nSharingIsOff,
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
