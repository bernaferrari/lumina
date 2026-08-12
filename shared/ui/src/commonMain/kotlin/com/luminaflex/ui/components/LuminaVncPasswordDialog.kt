package com.luminaflex.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.VncAuthMode

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LuminaVncPasswordDialog(
    visible: Boolean,
    displayName: String,
    authMode: VncAuthMode,
    initialUsername: String? = null,
    onDismiss: () -> Unit,
    onSubmit: (password: String, username: String?) -> Unit,
) {
    var password by remember(visible, displayName) { mutableStateOf("") }
    var username by remember(visible, displayName, initialUsername) { mutableStateOf(initialUsername.orEmpty()) }
    val needsUsername =
        authMode == VncAuthMode.MACOS_LOGIN ||
            (authMode == VncAuthMode.AUTO && initialUsername.isNullOrBlank())
    val canSubmit = password.isNotBlank() && (!needsUsername || username.isNotBlank())
    val passwordFocus = remember { FocusRequester() }
    fun submit() {
        if (canSubmit) onSubmit(password, username.takeIf { it.isNotBlank() })
    }

    LuminaExpressiveDialog(
        visible = visible,
        onDismiss = onDismiss,
        title = "Sign in to $displayName",
        confirmLabel = "Connect",
        confirmEnabled = canSubmit,
        onConfirm = ::submit,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text =
                when (authMode) {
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
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { passwordFocus.requestFocus() }),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text("Password") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }),
                modifier = Modifier.fillMaxWidth().focusRequester(passwordFocus),
            )
        }
    }
}
