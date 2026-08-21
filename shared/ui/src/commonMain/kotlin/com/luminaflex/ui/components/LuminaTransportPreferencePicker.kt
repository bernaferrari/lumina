package com.luminaflex.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.TransportPreference
import com.luminaflex.domain.model.isImplemented
import com.luminaflex.domain.model.userDescription

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LuminaTransportPreferencePicker(
    selected: TransportPreference,
    onSelected: (TransportPreference) -> Unit,
    modifier: Modifier = Modifier,
    /** When true, MOQ/QUIC pins are called out as LAN/direct-only (relay WAN uses WebRTC). */
    relaySessionContext: Boolean = false,
    advancedSurfaces: Boolean = false,
) {
    val options =
        TransportPreference.entries.filter { pref ->
            pref != TransportPreference.MOQ || advancedSurfaces
        }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            options.forEachIndexed { index, pref ->
                SegmentedButton(
                    selected = selected == pref,
                    onClick = { onSelected(pref) },
                    enabled = pref.isImplemented(),
                    shape =
                    SegmentedButtonDefaults.itemShape(
                        index = index,
                        count = options.size,
                    ),
                ) {
                    Text(
                        text =
                        when (pref) {
                            TransportPreference.AUTO -> "Auto"
                            TransportPreference.QUIC -> "QUIC"
                            TransportPreference.WEBRTC -> "WebRTC"
                            TransportPreference.MOQ -> "MOQ"
                        },
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }
        Text(
            text = selected.userDescription(),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (selected == TransportPreference.MOQ) {
            Text(
                text = "Video uses MoQT (relay on port 4443). Mouse and keyboard still use QUIC to the host.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.outline,
            )
        }

        val directOnlyTransport =
            selected == TransportPreference.MOQ ||
                selected == TransportPreference.QUIC
        if (relaySessionContext && directOnlyTransport) {
            val relayWarning =
                "Relay (9-digit ID): WAN sessions use WebRTC. " +
                    "QUIC and MOQ need direct reachability to the host (same LAN or Tailscale)."
            Text(
                text = relayWarning,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.outline,
            )
        }
    }
}
