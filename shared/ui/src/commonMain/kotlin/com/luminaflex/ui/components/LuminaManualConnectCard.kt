package com.luminaflex.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.luminaflex.ui.res.*
import org.jetbrains.compose.resources.stringResource

@Composable
fun LuminaManualConnectCard(onConnect: (String) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    var address by rememberSaveable { mutableStateOf("") }
    val addressFocus = remember { FocusRequester() }
    val colors = MaterialTheme.colorScheme
    val label = stringResource(Res.string.ux_address_label)
    fun connect() {
        if (enabled) address.trim().takeIf { it.isNotEmpty() }?.let(onConnect)
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                label,
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.clickable(enabled = enabled, interactionSource = null, indication = null) {
                    addressFocus.requestFocus()
                },
            )
            OutlinedTextField(
                value = address,
                onValueChange = { address = it },
                enabled = enabled,
                modifier = Modifier.fillMaxWidth().focusRequester(addressFocus).semantics { contentDescription = label },
                singleLine = true,
                placeholder = { Text(stringResource(Res.string.ux_address_placeholder)) },
                textStyle = MaterialTheme.typography.bodyLarge,
                shape = RoundedCornerShape(8.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = colors.surfaceContainerLow,
                    unfocusedContainerColor = colors.surfaceContainerLow,
                    unfocusedBorderColor = colors.outlineVariant,
                ),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go, autoCorrectEnabled = false),
                keyboardActions = KeyboardActions(onGo = { connect() }),
            )
            Text(
                stringResource(Res.string.ux_address_hint),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }
        Button(
            onClick = ::connect,
            enabled = enabled && address.isNotBlank(),
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text(stringResource(Res.string.connect)) }
    }
}
