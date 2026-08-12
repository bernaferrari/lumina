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

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LuminaRdpPasswordDialog(
    visible: Boolean,
    displayName: String,
    initialUsername: String? = null,
    initialDomain: String? = null,
    onDismiss: () -> Unit,
    onSubmit: (password: String, username: String, domain: String?) -> Unit,
) {
    var password by remember(visible, displayName) { mutableStateOf("") }
    var username by remember(visible, displayName, initialUsername) { mutableStateOf(initialUsername.orEmpty()) }
    var domain by remember(visible, displayName, initialDomain) { mutableStateOf(initialDomain.orEmpty()) }
    val canSubmit = password.isNotBlank() && username.isNotBlank()
    val domainFocus = remember { FocusRequester() }
    val passwordFocus = remember { FocusRequester() }
    fun submit() {
        if (canSubmit) onSubmit(password, username, domain.takeIf { it.isNotBlank() })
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
                text = "Enter your Windows username and password.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = username,
                onValueChange = { username = it },
                label = { Text("Username") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                keyboardActions = KeyboardActions(onNext = { domainFocus.requestFocus() }),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = domain,
                onValueChange = { domain = it },
                label = { Text("Domain (optional)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                keyboardActions = KeyboardActions(onNext = { passwordFocus.requestFocus() }),
                modifier = Modifier.fillMaxWidth().focusRequester(domainFocus),
            )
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
