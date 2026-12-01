package com.lumina.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.stringResource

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
    val l10nSystem = stringResource(Res.string.common_system)
    val l10nFunctionKeys = stringResource(Res.string.common_function_keys)
    if (!visible) return

    LuminaToolSheet(title = stringResource(Res.string.common_touch_bar), onDismiss = onDismiss, modifier = modifier) {
        LuminaDialogText(stringResource(Res.string.ui_brightness_volume_media_and_function_keys_for_th_2db3ba))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LuminaSectionLabel(l10nSystem)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                TouchBarChip(touchBarEscapeKey, onSendSpecialKey)
                touchBarMediaKeys.forEach { key -> TouchBarChip(key, onSendSpecialKey) }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LuminaSectionLabel(l10nFunctionKeys)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                touchBarFunctionKeys.forEach { key -> TouchBarChip(key, onSendSpecialKey) }
            }
        }
    }
}

@Composable
private fun TouchBarChip(key: RemoteSpecialKey, onSendSpecialKey: (RemoteSpecialKey) -> Unit) {
    LuminaKeyCap(key.label, onClick = { onSendSpecialKey(key) }, icon = key.icon, spokenLabel = key.spokenLabel)
}
