package com.luminaflex.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.luminaflex.ui.res.*
import com.luminaflex.ui.platform.prefersOnScreenKeyboard
import org.jetbrains.compose.resources.stringResource

@Composable
fun LuminaManualConnectCard(onConnect: (String) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    var address by rememberSaveable { mutableStateOf("") }
    val colors = MaterialTheme.colorScheme
    val label = stringResource(Res.string.ux_address_label)
    val addressFocus = remember { FocusRequester() }
    val inputMode = LocalInputModeManager.current
    LaunchedEffect(Unit) {
        if (!prefersOnScreenKeyboard || inputMode.inputMode == InputMode.Keyboard) addressFocus.requestFocus()
    }
    fun connect() {
        if (enabled) address.trim().takeIf { it.isNotEmpty() }?.let(onConnect)
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ConnectionFormField(
                value = address,
                onValueChange = { address = it },
                label = label,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
                focusRequester = addressFocus,
                placeholder = { Text(stringResource(Res.string.ux_address_placeholder)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go, autoCorrectEnabled = false),
                onSubmit = ::connect,
            )
            Text(
                stringResource(Res.string.ux_address_hint),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }
        OmarchyButton(
            onClick = ::connect,
            enabled = enabled && address.isNotBlank(),
            shape = RoundedCornerShape(4.dp),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text(stringResource(Res.string.connect)) }
    }
}
