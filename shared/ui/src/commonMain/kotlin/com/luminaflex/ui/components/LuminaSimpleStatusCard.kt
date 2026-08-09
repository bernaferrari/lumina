package com.luminaflex.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
fun LuminaSimpleStatusCard(tailscaleActive: Boolean, onConnectFromAnywhere: () -> Unit, modifier: Modifier = Modifier) {
    LuminaExpressiveSurface(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LuminaStatusDot(active = tailscaleActive)
                Column {
                    Text(
                        text = "Away from home Wi‑Fi?",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text =
                        if (tailscaleActive) {
                            "Private network is on — connect from anywhere securely."
                        } else {
                            "Turn on Tailscale (or use a relay code) to reach devices when traveling."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (!tailscaleActive) {
                FilledTonalButton(onClick = onConnectFromAnywhere) {
                    Text("Turn on")
                }
            } else {
                LuminaPathChip(label = "On", highlighted = true)
            }
        }
    }
}
