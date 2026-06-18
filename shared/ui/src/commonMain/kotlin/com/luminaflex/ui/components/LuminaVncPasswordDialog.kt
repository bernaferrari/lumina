package com.luminaflex.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.VncAuthMode

@Composable
fun LuminaVncPasswordDialog(
    visible: Boolean,
    displayName: String,
    authMode: VncAuthMode,
    initialUsername: String? = null,
    onDismiss: () -> Unit,
    onSubmit: (password: String, username: String?) -> Unit,
) {
    if (!visible) return

    var password by rememberSaveable { mutableStateOf("") }
    var username by rememberSaveable(initialUsername) { mutableStateOf(initialUsername.orEmpty()) }
    val needsUsername = authMode == VncAuthMode.MACOS_LOGIN ||
        (authMode == VncAuthMode.AUTO && initialUsername.isNullOrBlank())

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Sign in to $displayName") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = when (authMode) {
                        VncAuthMode.MACOS_LOGIN -> "Enter your Mac username and password for Screen Sharing."
                        VncAuthMode.VNC_PASSWORD -> "Enter the VNC password for this computer."
                        VncAuthMode.NONE -> "This server may still require credentials."
                        VncAuthMode.AUTO -> "Enter credentials for Screen Sharing or VNC."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (needsUsername) {
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text("Username") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("Password") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onSubmit(
                        password,
                        username.takeIf { it.isNotBlank() },
                    )
                },
                enabled = password.isNotBlank() && (!needsUsername || username.isNotBlank()),
            ) {
                Text("Connect")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}