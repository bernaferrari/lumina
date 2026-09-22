package com.luminaflex.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
fun LuminaSimpleStatusCard(tailscaleActive: Boolean, onConnectFromAnywhere: () -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Tailscale", style = MaterialTheme.typography.titleSmall)
            Text(
                if (tailscaleActive) "Private network connected" else "Connect outside your home network.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (!tailscaleActive) {
            OmarchyTextButton(onClick = onConnectFromAnywhere, modifier = Modifier.heightIn(min = 48.dp)) { Text("Set up") }
        } else {
            LuminaStatusDot(active = true)
        }
    }
}
