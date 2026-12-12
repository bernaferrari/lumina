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
import androidx.compose.material3.ButtonDefaults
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
import com.lumina.ui.theme.LuminaIconSize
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
    val l10nPasteText = stringResource(Res.string.common_paste_text)
    val l10nTypeText = stringResource(Res.string.common_type_text)
    val l10nPastesTheWholeBlock = stringResource(Res.string.common_pastes_the_whole_block_at_once)
    val l10nTypesEachCharacterAs = stringResource(Res.string.common_types_each_character_as_a_keystroke)
    val l10nSpecialKeys = stringResource(Res.string.common_special_keys)
    val l10nHideFunctionKeys = stringResource(Res.string.common_hide_function_keys)
    val l10nFunctionKeys = stringResource(Res.string.common_function_keys)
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
        title = stringResource(Res.string.common_keyboard),
        onDismiss = onDismiss,
        modifier = modifier,
        footer = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OmarchyTextButton(onClick = {
                    onReadClipboard()?.let { clip -> draft = if (draft.isEmpty()) clip else "$draft\n$clip" }
                }) {
                    Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Paste, null, Modifier.size(LuminaIconSize.Small))
                    Text(stringResource(Res.string.ui_from_clipboard_03d901), Modifier.padding(start = ButtonDefaults.IconSpacing))
                }
                OmarchyButton(onClick = ::send, enabled = draft.isNotEmpty(), modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (deliveryMode == RemoteTextDeliveryMode.PASTE) l10nPasteText else l10nTypeText)
                }
            }
        },
    ) {
        com.lumina.ui.components.settings.ConnectedChoiceRow(
            options = listOf(
                RemoteTextDeliveryMode.TYPE to stringResource(Res.string.sui_type),
                RemoteTextDeliveryMode.PASTE to stringResource(Res.string.add_paste),
            ),
            selected = deliveryMode,
            modifier = Modifier.fillMaxWidth(),
            onSelected = { deliveryMode = it },
        )
        ConnectionFormField(
            autoFocus = true,
            value = draft,
            onValueChange = { draft = it },
            label = stringResource(Res.string.fine_text_to_send),
            singleLine = false,
            minLines = 3,
            maxLines = 6,
            supportingText = {
                FormFieldHint(
                    if (deliveryMode == RemoteTextDeliveryMode.PASTE) {
                        l10nPastesTheWholeBlock
                    } else {
                        l10nTypesEachCharacterAs
                    },
                )
            },
        )
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LuminaSectionLabel(l10nSpecialKeys)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                (remoteModifierKeys + remoteNavigationKeys).forEach { key ->
                    LuminaKeyCap(key.label, onClick = { onSendSpecialKey(key) }, spokenLabel = key.spokenLabel)
                }
            }
            // The arrows stay together on one row so they never wrap into a stray single key.
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                remoteArrowKeys.forEach { key ->
                    LuminaKeyCap(key.label, onClick = { onSendSpecialKey(key) }, spokenLabel = key.spokenLabel)
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            com.lumina.ui.components.settings.SettingsDisclosure(
                if (showFunctionKeys) l10nHideFunctionKeys else l10nFunctionKeys,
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
