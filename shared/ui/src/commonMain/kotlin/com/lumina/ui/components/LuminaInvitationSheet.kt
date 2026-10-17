package com.lumina.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.ui.res.*
import com.lumina.ui.text.fill
import org.jetbrains.compose.resources.stringResource

/** "482913076" → "482 913 076", the way the ID is read aloud. */
internal fun groupedLuminaId(id: String): String = id.filter(Char::isDigit).chunked(3).joinToString(" ")

/**
 * Invite a device: leads with the 9-digit ID and password, the AnyDesk way of reading a
 * computer to someone, with the QR code and link one tab away for a device in reach.
 *
 * @param deviceId  This computer's Lumina ID on the connection server; null when not registered.
 * @param password  Its password, when this device still knows it.
 * @param url       App deep link (`lumina://…`); null while loading or unavailable.
 * @param webUrl    Web link that opens the app when installed and the browser otherwise.
 * @param onCopy    Invoked with the text to copy; the caller owns the clipboard and toast.
 */
@Composable
fun LuminaInvitationSheet(
    visible: Boolean,
    url: String?,
    webUrl: String?,
    isLoading: Boolean,
    onCopy: (String) -> Unit,
    onDismiss: () -> Unit,
    deviceId: String? = null,
    password: String? = null,
) {
    val l10nLuminaIdNpassword = stringResource(Res.string.common_lumina_id_npassword)
    val l10nCopyId = stringResource(Res.string.common_copy_id)
    val l10nCopyIdAndPassword = stringResource(Res.string.common_copy_id_and_password)
    val l10nId = stringResource(Res.string.common_id)
    val l10nQrCode = stringResource(Res.string.common_qr_code)
    if (!visible) return
    val link = webUrl ?: url
    val hasId = !deviceId.isNullOrBlank()
    var showLink by rememberSaveable { mutableStateOf(!hasId) }
    val idText = deviceId?.let(::groupedLuminaId)
    LuminaConnectionDialog(
        title = stringResource(Res.string.ui_invite_a_device_f5b385),
        onDismiss = onDismiss,
        footer = {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                when {
                    !showLink && idText != null -> OmarchyButton(
                        onClick = { onCopy(if (password.isNullOrBlank()) idText else l10nLuminaIdNpassword.fill(idText, password)) },
                        modifier = Modifier.heightIn(min = 48.dp),
                        shape = RoundedCornerShape(4.dp),
                    ) { Text(if (password.isNullOrBlank()) l10nCopyId else l10nCopyIdAndPassword) }
                    // One link: the web link opens Lumina where it's installed and the browser app where it isn't.
                    showLink && link != null -> OmarchyButton(
                        onClick = { onCopy(link) },
                        modifier = Modifier.heightIn(min = 48.dp),
                        shape = RoundedCornerShape(4.dp),
                    ) { Text(stringResource(Res.string.ui_copy_link_dbf362)) }
                    else -> OmarchyButton(
                        onClick = onDismiss,
                        modifier = Modifier.heightIn(min = 48.dp),
                        shape = RoundedCornerShape(4.dp),
                    ) {
                        Text(stringResource(Res.string.settings_done))
                    }
                }
            }
        },
    ) {
        if (hasId) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                InviteTab(l10nId, selected = !showLink) { showLink = false }
                InviteTab(l10nQrCode, selected = showLink) { showLink = true }
            }
        }
        if (!showLink && idText != null) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                InviteValue(label = stringResource(Res.string.ui_lumina_id_473445), value = idText, large = true)
                if (!password.isNullOrBlank()) {
                    InviteValue(label = stringResource(Res.string.ui_password_8be3c9), value = password, large = false)
                } else {
                    LuminaDialogText(stringResource(Res.string.ui_the_password_is_the_one_you_saved_when_this_comp_3a3de8))
                }
                LuminaDialogText(
                    stringResource(Res.string.ui_on_the_other_device_choose_add_computer_and_type_a400c8),
                )
            }
        } else {
            when {
                isLoading && link == null -> Row(verticalAlignment = Alignment.CenterVertically) {
                    LuminaLoadingIndicator(size = 20.dp)
                    Spacer(Modifier.width(12.dp))
                    Text(stringResource(Res.string.ui_making_an_invitation_adaa33), style = MaterialTheme.typography.bodyMedium)
                }
                link != null -> {
                    LuminaDialogText(stringResource(Res.string.ui_scan_it_with_the_other_device_s_camera_or_send_i_eeefb6))
                    LuminaQrCode(content = link, modifier = Modifier.align(Alignment.CenterHorizontally))
                    Text(
                        text = link,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = MaterialTheme.typography.bodyMedium.fontFamily,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(4.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    )
                }
                else -> LuminaDialogText(stringResource(Res.string.ui_invitations_need_a_connection_server_add_one_in__98cc54))
            }
        }
    }
}

@Composable
private fun InviteTab(label: String, selected: Boolean, onClick: () -> Unit) {
    Column(
        Modifier
            .heightIn(min = 40.dp)
            .semantics { this.selected = selected }
            .clickable(role = Role.Tab, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge.copy(letterSpacing = 0.sp),
            color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Box(
            Modifier
                .width(28.dp)
                .height(2.dp)
                .background(if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface.copy(alpha = 0f)),
        )
    }
}

@Composable
private fun InviteValue(label: String, value: String, large: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        SelectionContainer {
            Text(
                value,
                fontFamily = MaterialTheme.typography.bodyMedium.fontFamily,
                fontWeight = if (large) FontWeight.Bold else FontWeight.Medium,
                fontSize = if (large) 34.sp else 20.sp,
                letterSpacing = if (large) 1.sp else 0.5.sp,
                color = if (large) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}
