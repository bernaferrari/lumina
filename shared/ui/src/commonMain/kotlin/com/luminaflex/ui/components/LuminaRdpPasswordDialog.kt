package com.luminaflex.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.unit.dp
import com.luminaflex.ui.platform.prefersOnScreenKeyboard
import com.luminaflex.ui.res.*
import org.jetbrains.compose.resources.stringResource

@Composable
fun LuminaRdpPasswordDialog(
    visible: Boolean,
    displayName: String,
    initialUsername: String? = null,
    initialDomain: String? = null,
    onDismiss: () -> Unit,
    onSubmit: (password: String, username: String, domain: String?) -> Unit,
) {
    if (!visible) return
    var password by remember(displayName) { mutableStateOf("") }
    var username by remember(displayName, initialUsername) { mutableStateOf(initialUsername.orEmpty()) }
    var domain by remember(displayName, initialDomain) { mutableStateOf(initialDomain.orEmpty()) }
    val canSubmit = password.isNotBlank() && username.isNotBlank()
    val usernameFocus = remember { FocusRequester() }
    val domainFocus = remember { FocusRequester() }
    val passwordFocus = remember { FocusRequester() }
    val inputMode = LocalInputModeManager.current
    fun submit() {
        if (canSubmit) onSubmit(password, username, domain.takeIf { it.isNotBlank() })
    }
    LuminaConnectionDialog(
        title = stringResource(Res.string.auth_sign_in),
        onDismiss = onDismiss,
        footer = {
            OmarchyButton(
                onClick = ::submit,
                enabled = canSubmit,
                shape = RoundedCornerShape(4.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text(stringResource(Res.string.connect))
            }
        },
    ) {
        Text(displayName, style = MaterialTheme.typography.titleSmall)
        Text(
            stringResource(Res.string.auth_rdp_help),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Column(
            Modifier.fillMaxWidth().onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && (event.key == Key.Enter || event.key == Key.NumPadEnter)) {
                    submit()
                    true
                } else {
                    false
                }
            },
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ConnectionFormField(
                value = username,
                onValueChange = { username = it },
                label = stringResource(Res.string.field_username),
                focusRequester = usernameFocus,
                keyboardActions = KeyboardActions(onNext = { domainFocus.requestFocus() }),
            )
            ConnectionFormField(
                value = domain,
                onValueChange = { domain = it },
                label = stringResource(Res.string.field_domain_optional),
                focusRequester = domainFocus,
                keyboardActions = KeyboardActions(onNext = { passwordFocus.requestFocus() }),
            )
            ConnectionPasswordField(password, { password = it }, passwordFocus, ::submit)
        }
        LaunchedEffect(displayName) {
            if (!prefersOnScreenKeyboard || inputMode.inputMode == InputMode.Keyboard) {
                if (username.isBlank()) usernameFocus.requestFocus() else passwordFocus.requestFocus()
            }
        }
    }
}
