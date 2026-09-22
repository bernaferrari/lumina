package com.luminaflex.ui.components

import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.luminaflex.ui.platform.luminaSafeDrawingPadding

/** How multi-line text is delivered to the remote host. */
enum class RemoteTextDeliveryMode {
    /** Clipboard + Cmd/Ctrl+V — preserves newlines, best for terminals. */
    PASTE,

    /** Simulated keystrokes — use for fields that reject paste. */
    TYPE,
}

/**
 * Optional on-screen keyboard for typing into a remote session from touch devices.
 * Supports multi-line paste (terminal-style) without tapping Enter per line.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun LuminaRemoteKeyboardSheet(
    visible: Boolean,
    onDismiss: () -> Unit,
    onSendText: (String, RemoteTextDeliveryMode) -> Unit,
    onReadClipboard: () -> String?,
    onSendSpecialKey: (RemoteSpecialKey) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    if (!visible) return

    var draft by remember(visible) { mutableStateOf("") }
    var showFunctionKeys by remember { mutableStateOf(false) }
    var deliveryMode by remember(visible) { mutableStateOf(RemoteTextDeliveryMode.TYPE) }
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
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp)
                .luminaSafeDrawingPadding()
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(
                    imageVector = Icons.Rounded.Keyboard,
                    contentDescription = "Remote keyboard",
                    tint = MaterialTheme.colorScheme.primary,
                )
                Column {
                    Text(
                        text = "Remote keyboard",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text =
                        when (deliveryMode) {
                            RemoteTextDeliveryMode.PASTE ->
                                "Paste a complete block of text, including line breaks."
                            RemoteTextDeliveryMode.TYPE ->
                                "Send text as individual keystrokes."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                RemoteTextDeliveryMode.entries.forEach { mode ->
                    SegmentedButton(
                        selected = deliveryMode == mode,
                        onClick = { deliveryMode = mode },
                        shape = RoundedCornerShape(2.dp),
                    ) {
                        Text(
                            when (mode) {
                                RemoteTextDeliveryMode.PASTE -> "Paste"
                                RemoteTextDeliveryMode.TYPE -> "Type"
                            },
                        )
                    }
                }
            }

            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Text to send") },
                placeholder = {
                    Text(
                        if (deliveryMode == RemoteTextDeliveryMode.PASTE) {
                            "Paste or type multi-line text…"
                        } else {
                            "Start typing…"
                        },
                    )
                },
                minLines = 3,
                maxLines = 5,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OmarchyOutlinedButton(
                    shape = RoundedCornerShape(4.dp),
                    onClick = {
                        onReadClipboard()?.let { clip ->
                            draft = if (draft.isEmpty()) clip else "$draft\n$clip"
                        }
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Rounded.ContentPaste, contentDescription = null)
                    Text("Clipboard", modifier = Modifier.padding(start = 6.dp))
                }
                OmarchyButton(
                    shape = RoundedCornerShape(4.dp),
                    onClick = {
                        if (draft.isNotEmpty()) {
                            onSendText(draft, deliveryMode)
                            draft = ""
                        }
                    },
                    enabled = draft.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = null)
                    Text(
                        when (deliveryMode) {
                            RemoteTextDeliveryMode.PASTE -> "Paste text"
                            RemoteTextDeliveryMode.TYPE -> "Send text"
                        },
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Special keys",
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
                    (remoteNavigationKeys + remoteModifierKeys + remoteArrowKeys).forEach { key ->
                        FilterChip(
                            shape = RoundedCornerShape(4.dp),
                            selected = false,
                            onClick = { onSendSpecialKey(key) },
                            label = { Text(key.label) },
                        )
                    }
                }
                OmarchyTextButton(onClick = {
                    showFunctionKeys = !showFunctionKeys
                }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(if (showFunctionKeys) "Hide function keys" else "Show function keys")
                }
                if (showFunctionKeys) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        remoteFunctionKeys.forEach { key ->
                            FilterChip(
                                shape = RoundedCornerShape(4.dp),
                                selected = false,
                                onClick = { onSendSpecialKey(key) },
                                label = { Text(key.label) },
                            )
                        }
                    }
                }
            }
        }
    }
}
