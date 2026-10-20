package com.lumina.ui.platform

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lumina.ui.components.OmarchyAlertDialog
import com.lumina.ui.components.OmarchyButton
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.stringResource

/** Shared dialog chrome while the OS-selected destination receives its copy. */
@Composable
internal fun ReceivedFileSaveDialog(name: String, progress: Float, cancelling: Boolean, onCancel: () -> Unit) {
    val l10nCancelling = stringResource(Res.string.platform_cancelling)
    val l10nSavingFile = stringResource(Res.string.platform_saving_file)
    OmarchyAlertDialog(
        onDismissRequest = { if (!cancelling) onCancel() },
        title = { Text(if (cancelling) l10nCancelling else l10nSavingFile) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(name)
                LinearProgressIndicator(progress = { progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                Text(stringResource(Res.string.pio_save_progress_percent, (progress.coerceIn(0f, 1f) * 100).toInt()))
            }
        },
        confirmButton = {
            OmarchyTextButton(onClick = onCancel, enabled = !cancelling, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(Res.string.cancel))
            }
        },
    )
}

@Composable
internal fun ReceivedFileActionsDialog(name: String, onSave: () -> Unit, onShare: () -> Unit, onCancel: () -> Unit) {
    OmarchyAlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(Res.string.ui_received_file_c23c37)) },
        text = { Text(name) },
        dismissButton = {
            OmarchyTextButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(Res.string.cancel)) }
        },
        confirmButton = {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OmarchyTextButton(onClick = onShare, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(Res.string.ui_share_29887a))
                }
                OmarchyButton(onClick = onSave, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(Res.string.ui_save_to_device_eaf8bd))
                }
            }
        },
    )
}
