package com.luminaflex.ui.components

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

/**
 * Share-this-computer sheet: shows the generated invitation link (and web fallback)
 * with copy buttons so another Lumina install can auto-fill its connect form.
 *
 * @param url      App deep link (`lumina://connect?…`); null while loading or unavailable.
 * @param webUrl   Optional `https://relay/#…` fallback for viewers without the app installed.
 * @param isLoading True while the relay invitation is being generated.
 * @param onCopy   Invoked with the selected link; the caller owns clipboard + toast.
 * @param onDismiss Closes the sheet.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LuminaInvitationSheet(
    visible: Boolean,
    url: String?,
    webUrl: String?,
    isLoading: Boolean,
    onCopy: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    if (!visible) return
    val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Share invitation", style = MaterialTheme.typography.headlineSmall)
            Text(
                text = "Send this link to someone with Lumina. It opens a connect form " +
                    "pre-filled with this device's ID — they just enter their side and connect.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (isLoading && url == null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    LuminaLoadingIndicator(size = 20.dp)
                    Spacer(Modifier.width(12.dp))
                    Text(
                        "Generating invitation…",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            } else if (url != null) {
                // QR for the app deep link so a phone can scan instead of type.
                // The web link is a superset that also works without the app, so
                // prefer it for the scannable code when both are available.
                LuminaQrCode(
                    content = webUrl ?: url,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
                InvitationLinkRow(label = "App link", value = url, onCopy = onCopy)
                webUrl?.let { InvitationLinkRow(label = "Web link", value = it, onCopy = onCopy) }
            } else {
                Text(
                    "Register this device with a relay to generate a shareable invitation.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Button(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
            ) {
                Text("Done")
            }
        }
    }
}

@Composable
private fun InvitationLinkRow(label: String, value: String, onCopy: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .horizontalScroll(rememberScrollState())
                .widthIn(max = 480.dp),
        )
        FilledTonalButton(
            onClick = { onCopy(value) },
            shape = MaterialTheme.shapes.large,
        ) {
            Text("Copy $label")
        }
    }
}
