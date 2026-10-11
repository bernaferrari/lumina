package com.lumina.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.stringResource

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
    fun send() {
        if (draft.isNotEmpty()) {
            onSendText(draft, deliveryMode)
            draft = ""
        }
    }
    LuminaToolSheet(
        title = stringResource(Res.string.ui_keyboard_6662c4),
        onDismiss = onDismiss,
        modifier = modifier,
        footer = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OmarchyTextButton(onClick = {
                    onReadClipboard()?.let { clip -> draft = if (draft.isEmpty()) clip else "$draft\n$clip" }
                }) {
                    Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Paste, null, Modifier.size(16.dp))
                    Text(stringResource(Res.string.ui_from_clipboard_03d901), Modifier.padding(start = 6.dp))
                }
                OmarchyButton(onClick = ::send, enabled = draft.isNotEmpty(), modifier = Modifier.heightIn(min = 44.dp)) {
                    Text(if (deliveryMode == RemoteTextDeliveryMode.PASTE) "Paste text" else "Type text")
                }
            }
        },
    ) {
        com.lumina.ui.components.settings.ConnectedChoiceRow(
            options = listOf(RemoteTextDeliveryMode.TYPE to "Type", RemoteTextDeliveryMode.PASTE to "Paste"),
            selected = deliveryMode,
            modifier = Modifier.fillMaxWidth(),
            onSelected = { deliveryMode = it },
        )
        ConnectionFormField(
            autoFocus = true,
            value = draft,
            onValueChange = { draft = it },
            label = stringResource(Res.string.ui_text_to_send_352710),
            singleLine = false,
            minLines = 3,
            maxLines = 6,
            supportingText = {
                FormFieldHint(
                    if (deliveryMode == RemoteTextDeliveryMode.PASTE) {
                        "Pastes the whole block at once, line breaks included."
                    } else {
                        "Types each character as a keystroke."
                    },
                )
            },
        )
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LuminaSectionLabel("Special keys")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                (remoteModifierKeys + remoteNavigationKeys + remoteArrowKeys).forEach { key ->
                    LuminaKeyCap(key.label, onClick = { onSendSpecialKey(key) })
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            com.lumina.ui.components.settings.SettingsDisclosure(
                if (showFunctionKeys) "Hide function keys" else "Function keys",
                showFunctionKeys,
            ) { showFunctionKeys = !showFunctionKeys }
            if (showFunctionKeys) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    remoteFunctionKeys.forEach { key -> LuminaKeyCap(key.label, onClick = { onSendSpecialKey(key) }) }
                }
            }
        }
    }
}
