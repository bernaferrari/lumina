package com.luminaflex.ui.components.session

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.luminaflex.ui.components.OmarchyAlertDialog
import com.luminaflex.ui.components.OmarchyButton
import com.luminaflex.ui.components.OmarchyTextButton
import com.luminaflex.ui.res.*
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
                OutlinedTextField(
                    value = targetDeviceId,
                    onValueChange = { targetDeviceId = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text(stringResource(Res.string.ux_transfer_device)) },
                    supportingText = { Text(stringResource(Res.string.ux_transfer_helper)) },
                )
                OutlinedTextField(
                    value = message,
                    onValueChange = { message = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Message (optional)") },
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
        dismissButton = { OmarchyTextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
