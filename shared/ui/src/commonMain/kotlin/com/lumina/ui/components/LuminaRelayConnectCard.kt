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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

@Composable
fun LuminaRelayConnectCard(
    isHosting: Boolean,
    myDeviceId: String?,
    myDevicePassword: String?,
    onConnect: (deviceId: String, password: String) -> Unit,
    modifier: Modifier = Modifier,
    embedded: Boolean = false,
) {
    var deviceId by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }

    val content: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                text = "Connect with a code",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = "Someone shared a 9-digit ID and password with you? Enter them here.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (isHosting && !myDeviceId.isNullOrBlank()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Your device ID",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = myDeviceId,
                        style = MaterialTheme.typography.headlineSmall,
                        fontFamily = MaterialTheme.typography.bodyMedium.fontFamily,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    if (!myDevicePassword.isNullOrBlank()) {
                        Text(
                            text = "Password: $myDevicePassword",
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = MaterialTheme.typography.bodyMedium.fontFamily,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Text(
                            text = "Password saved on this device — share the one you saved when you first registered.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = "Give this ID and password to the person who needs to connect to you.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ConnectionFormField(
                    autoFocus = true,
                    value = deviceId,
                    onValueChange = { deviceId = it.filter { character -> character in '0'..'9' }.take(9) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = "Connection code",
                    placeholder = { Text("123456789") },
                    keyboardOptions =
                    KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Next,
                    ),
                )
                ConnectionFormField(
                    value = password,
                    onValueChange = { password = it.take(32) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = "Password",
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions =
                    KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Go,
                    ),
                    onSubmit = {
                        val id = deviceId.trim()
                        val pass = password.trim()
                        if (id.length == 9 && pass.isNotEmpty()) onConnect(id, pass)
                    },
                )
            }

            OmarchyButton(
                onClick = {
                    val id = deviceId.trim()
                    val pass = password.trim()
                    if (id.length == 9 && pass.isNotEmpty()) onConnect(id, pass)
                },
                enabled = deviceId.length == 9 && password.isNotBlank(),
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
