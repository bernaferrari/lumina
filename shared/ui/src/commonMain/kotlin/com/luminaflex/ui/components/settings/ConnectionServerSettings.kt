package com.luminaflex.ui.components.settings

import androidx.compose.ui.Modifier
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
    SettingsGroupItem {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ConnectionFormField(
                value = address,
                label = "Connection server",
                placeholder = { Text("https://relay.example.com") },
                isError = address.isNotBlank() && normalizedRelay == null,
                supportingText = if (address.isNotBlank() && normalizedRelay == null) {
                    { Text("Enter an http:// or https:// address.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                } else {
                    null
                },
                onValueChange = onAddressChanged,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Done),
                onSubmit = { if (relayChanged) onSave() },
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (hasSavedRelay) {
                    OmarchyTextButton(
                        onClick = onRemove,
                        colors = androidx.compose.material3.ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) { Text("Remove server") }
                }
                OmarchyButton(onClick = onSave, enabled = relayChanged, modifier = Modifier.heightIn(min = 40.dp)) {
                    Text(if (hasSavedRelay && normalizedRelay == savedAddress.trimEnd('/')) "Saved" else "Save server")
                }
            }
        }
    }
}
