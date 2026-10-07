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

/** Shared dialog chrome while the OS-selected destination receives its copy. */
@Composable
internal fun ReceivedFileSaveDialog(name: String, progress: Float, cancelling: Boolean, onCancel: () -> Unit) {
    OmarchyAlertDialog(
        onDismissRequest = { if (!cancelling) onCancel() },
        title = { Text(if (cancelling) "Cancelling…" else "Saving file") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(name)
                LinearProgressIndicator(progress = { progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                Text("${(progress.coerceIn(0f, 1f) * 100).toInt()}%")
            }
        },
        confirmButton = {
            OmarchyTextButton(onClick = onCancel, enabled = !cancelling, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Cancel")
            }
        },
    )
}

@Composable
internal fun ReceivedFileActionsDialog(name: String, onSave: () -> Unit, onShare: () -> Unit, onCancel: () -> Unit) {
    OmarchyAlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Received file") },
        text = { Text(name) },
        dismissButton = {
            OmarchyTextButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
        },
        confirmButton = {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OmarchyTextButton(onClick = onShare, modifier = Modifier.heightIn(min = 48.dp)) { Text("Share") }
                OmarchyButton(onClick = onSave, modifier = Modifier.heightIn(min = 48.dp)) { Text("Save to device") }
            }
        },
    )
}
