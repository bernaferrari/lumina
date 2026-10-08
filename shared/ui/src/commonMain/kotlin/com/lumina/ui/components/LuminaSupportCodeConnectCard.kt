package com.lumina.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

/** One-time 6-digit code from the person sharing their screen (CRD-style remote support). */
@Composable
fun LuminaSupportCodeConnectCard(onConnect: (String) -> Unit, modifier: Modifier = Modifier, embedded: Boolean = false) {
    var code by rememberSaveable { mutableStateOf("") }
    val content: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                text = "Connect with a support code",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = "Enter the 6-digit code they see while sharing. No password needed.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ConnectionFormField(
                autoFocus = true,
                value = code,
                onValueChange = { code = it.filter { character -> character in '0'..'9' }.take(6) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = "Support code",
                placeholder = { Text("6-digit code") },
                keyboardOptions =
                KeyboardOptions(
                    keyboardType = KeyboardType.Number,
                    imeAction = ImeAction.Go,
                ),
                onSubmit = { if (code.length == 6) onConnect(code) },
            )
            OmarchyButton(
                onClick = { onConnect(code) },
                enabled = code.length == 6,
                shape = RoundedCornerShape(4.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text("Connect")
            }
        }
    }
    if (embedded) {
        content()
    } else {
        LuminaExpressiveSurface(modifier = modifier) { content() }
    }
}
