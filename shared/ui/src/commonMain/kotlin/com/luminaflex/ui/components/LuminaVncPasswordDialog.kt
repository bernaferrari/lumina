package com.luminaflex.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.VncAuthMode
import com.luminaflex.ui.platform.prefersOnScreenKeyboard
import com.luminaflex.ui.res.*
import org.jetbrains.compose.resources.stringResource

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
    var password by remember(displayName, authMode) { mutableStateOf("") }
    var username by remember(displayName, initialUsername) { mutableStateOf(initialUsername.orEmpty()) }
    val needsUsername = authMode == VncAuthMode.MACOS_LOGIN || (authMode == VncAuthMode.AUTO && initialUsername.isNullOrBlank())
    val canSubmit = password.isNotBlank() && (!needsUsername || username.isNotBlank())
    val usernameFocus = remember { FocusRequester() }
    val passwordFocus = remember { FocusRequester() }
    val inputMode = LocalInputModeManager.current
    fun submit() {
        if (canSubmit) onSubmit(password, username.takeIf { it.isNotBlank() })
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
            stringResource(
                when (authMode) {
                    VncAuthMode.MACOS_LOGIN -> Res.string.auth_mac_help
                    VncAuthMode.VNC_PASSWORD -> Res.string.auth_vnc_help
                    VncAuthMode.NONE -> Res.string.auth_none_help
                    VncAuthMode.AUTO -> Res.string.auth_auto_help
                },
            ),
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
            if (needsUsername) {
                ConnectionFormField(
                    value = username,
                    onValueChange = { username = it },
                    label = stringResource(Res.string.field_username),
                    focusRequester = usernameFocus,
                    keyboardActions = KeyboardActions(onNext = { passwordFocus.requestFocus() }),
                )
            }
            ConnectionPasswordField(password, { password = it }, passwordFocus, ::submit)
        }
        LaunchedEffect(displayName) {
            if (!prefersOnScreenKeyboard || inputMode.inputMode == InputMode.Keyboard) {
                if (needsUsername && username.isBlank()) usernameFocus.requestFocus() else passwordFocus.requestFocus()
            }
        }
    }
}

@Composable
internal fun ConnectionPasswordField(value: String, onValueChange: (String) -> Unit, focus: FocusRequester, onSubmit: () -> Unit) {
    var revealed by remember { mutableStateOf(false) }
    ConnectionFormField(
        value = value,
        onValueChange = onValueChange,
        label = stringResource(Res.string.auth_password),
        focusRequester = focus,
        visualTransformation = if (revealed) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
        onSubmit = onSubmit,
        trailingIcon = {
            IconButton(onClick = {
                revealed = !revealed
                focus.requestFocus()
            }) {
                Icon(
                    if (revealed) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                    stringResource(if (revealed) Res.string.auth_hide_password else Res.string.auth_show_password),
                )
            }
        },
    )
}
