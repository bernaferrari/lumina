package com.luminaflex.ui.components

import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.luminaflex.ui.platform.luminaSafeDrawingPadding

/**
 * Mac Touch Bar controls for VNC sessions targeting macOS Screen Sharing.
 * Sends brightness, volume, media, Esc, and F1–F12 keys to the remote host.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun LuminaTouchBarSheet(
    visible: Boolean,
    onDismiss: () -> Unit,
    onSendSpecialKey: (RemoteSpecialKey) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!visible) return

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(4.dp),
        containerColor = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
        dragHandle = { LuminaToolSheetDismiss(onDismiss) },
        modifier = modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(4.dp)),
    ) {
        Column(
            modifier =
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp)
                .luminaSafeDrawingPadding()
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(
                    imageVector = Icons.Rounded.Keyboard,
                    contentDescription = "Touch Bar",
                    tint = MaterialTheme.colorScheme.primary,
                )
                Column {
                    Text(
                        text = "Mac Touch Bar",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "Brightness, volume, media, and function keys for the remote Mac.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "System",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier =
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    TouchBarChip(touchBarEscapeKey, onSendSpecialKey)
                    touchBarMediaKeys.forEach { key ->
                        TouchBarChip(key, onSendSpecialKey)
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Function keys",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    touchBarFunctionKeys.forEach { key ->
                        TouchBarChip(key, onSendSpecialKey)
                    }
                }
            }
        }
    }
}

@Composable
private fun TouchBarChip(key: RemoteSpecialKey, onSendSpecialKey: (RemoteSpecialKey) -> Unit) {
    FilterChip(
        shape = RoundedCornerShape(4.dp),
        selected = false,
        onClick = { onSendSpecialKey(key) },
        label = { Text(key.label) },
        leadingIcon =
        key.icon?.let { icon ->
            {
                Icon(
                    imageVector = icon,
                    contentDescription = key.label,
                    modifier = Modifier.padding(end = 0.dp),
                )
            }
        },
    )
}
