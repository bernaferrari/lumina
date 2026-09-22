package com.luminaflex.ui.components.settings

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import com.luminaflex.ui.components.ConnectionFormField
import com.luminaflex.ui.components.OmarchyButton
import com.luminaflex.ui.components.OmarchyTextButton
import com.luminaflex.ui.viewmodel.home.HomeConnectValidation

@Composable
internal fun ConnectionServerSettings(
    address: String,
    savedAddress: String,
    onAddressChanged: (String) -> Unit,
    onSave: () -> Unit,
    onRemove: () -> Unit,
) {
    val hasSavedRelay = savedAddress.isNotBlank()
    val normalizedRelay = HomeConnectValidation.normalizeRelayUrl(address)
    val relayChanged = normalizedRelay != null && normalizedRelay != savedAddress.trimEnd('/')
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ConnectionFormField(
            value = address,
            label = "Connection server",
            placeholder = { Text("https://relay.example.com") },
            isError = address.isNotBlank() && normalizedRelay == null,
            supportingText = if (address.isNotBlank() && normalizedRelay == null) {
                { Text("Enter an http:// or https:// address.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            } else null,
            onValueChange = onAddressChanged,
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Done),
            onSubmit = { if (relayChanged) onSave() },
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OmarchyButton(onClick = onSave, enabled = relayChanged) {
                Text(if (hasSavedRelay && normalizedRelay == savedAddress.trimEnd('/')) "Saved" else "Save server")
            }
            if (hasSavedRelay) {
                OmarchyTextButton(onClick = onRemove) { Text("Remove server") }
            }
        }
    }
}
