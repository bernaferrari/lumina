package com.luminaflex.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LuminaRenameHostDialog(visible: Boolean, currentName: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var name by remember(visible, currentName) { mutableStateOf(currentName) }

    LuminaExpressiveDialog(
        visible = visible,
        onDismiss = onDismiss,
        title = "Rename computer",
        confirmLabel = "Save",
        confirmEnabled = name.trim().isNotEmpty(),
        onConfirm = { onConfirm(name.trim()) },
    ) {
        Column {
            Text(
                text = "This name appears in My computers on this device.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(12.dp))
            ConnectionFormField(
                value = name,
                onValueChange = { name = it },
                label = "Display name",
                onSubmit = { if (name.isNotBlank()) onConfirm(name.trim()) },
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    imeAction = androidx.compose.ui.text.input.ImeAction.Done,
                ),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
