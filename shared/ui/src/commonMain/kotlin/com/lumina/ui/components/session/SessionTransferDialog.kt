package com.lumina.ui.components.session

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import com.lumina.ui.components.ConnectionFormField
import com.lumina.ui.components.FormFieldHint
import com.lumina.ui.components.OmarchyAlertDialog
import com.lumina.ui.components.OmarchyButton
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.stringResource

/**
 * Collects the target device id (and an optional message) for handing the live
 * session off to another device. Invokes [onTransfer] only when a non-blank
 * target id is supplied; [onDismiss] fires on cancel / outside dismiss.
 */
@Composable
fun SessionTransferDialog(onDismiss: () -> Unit, onTransfer: (targetDeviceId: String, message: String?) -> Unit) {
    var targetDeviceId by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    val targetValid = targetDeviceId.isNotBlank()

    OmarchyAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.ux_transfer_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    stringResource(Res.string.ux_transfer_body),
                    style = MaterialTheme.typography.bodySmall,
                )
                ConnectionFormField(
                    autoFocus = true,
                    value = targetDeviceId,
                    onValueChange = { targetDeviceId = it },
                    label = stringResource(Res.string.ux_transfer_device),
                    placeholder = { Text(stringResource(Res.string.ui_9_digit_id_a9701f)) },
                    supportingText = { FormFieldHint(stringResource(Res.string.ux_transfer_helper)) },
                )
                ConnectionFormField(
                    value = message,
                    onValueChange = { message = it },
                    label = stringResource(Res.string.ui_note_optional_4e3956),
                    placeholder = { Text(stringResource(Res.string.ui_e_g_picking_this_up_on_the_laptop_806bc9)) },
                    singleLine = false,
                    maxLines = 3,
                )
            }
        },
        confirmButton = {
            OmarchyButton(
                onClick = {
                    val trimmed = targetDeviceId.trim()
                    if (trimmed.isNotEmpty()) {
                        onTransfer(trimmed, message.trim().takeIf { it.isNotEmpty() })
                    }
                },
                enabled = targetValid,
            ) {
                Text(stringResource(Res.string.ux_transfer_action))
            }
        },
        dismissButton = { OmarchyTextButton(onClick = onDismiss) { Text(stringResource(Res.string.cancel)) } },
    )
}
