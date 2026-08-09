package com.luminaflex.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
fun LuminaRelayUrlCard(
    relayUrlDraft: String,
    onRelayUrlDraftChange: (String) -> Unit,
    onApply: () -> Unit,
    modifier: Modifier = Modifier,
    title: String = "Connect from anywhere",
    description: String =
        "Paste your Lumina relay address (from your IT team or self-hosted server). " +
            "We'll fetch TURN settings and enable 9-digit ID + support codes.",
) {
    LuminaExpressiveSurface(modifier = modifier) {
        Column(
            modifier = Modifier.padding(4.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = relayUrlDraft,
                onValueChange = onRelayUrlDraftChange,
                label = { Text("Relay URL") },
                placeholder = { Text("https://relay.example.com") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = onApply,
                enabled = relayUrlDraft.trim().isNotEmpty(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Save relay")
            }
        }
    }
}
