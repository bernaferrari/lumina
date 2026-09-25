package com.lumina.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.lumina.ui.platform.prefersOnScreenKeyboard
import com.lumina.ui.res.Res
import com.lumina.ui.res.auth_hide_password
import com.lumina.ui.res.auth_password
import com.lumina.ui.res.auth_show_password
import com.lumina.ui.res.auth_sign_in
import com.lumina.ui.res.connect
import com.lumina.ui.res.field_domain_optional
import com.lumina.ui.res.field_username
import org.jetbrains.compose.resources.stringResource

/**
 * One sign-in form for the protocol credential dialogs. The VNC and RDP dialogs differ only in
 * their field set: which of the username/domain fields appear, whether the username is required,
 * the help line, and the key that clears a stale password ([resetKey] — VNC resets when the auth
 * mode changes, RDP only when the computer does, i.e. never while shown).
 */
@Composable
internal fun ProtocolCredentialsDialog(
    displayName: String,
    resetKey: Any?,
    helpText: String,
    showUsername: Boolean,
    usernameRequired: Boolean,
    showDomain: Boolean,
    initialUsername: String?,
    initialDomain: String?,
    onDismiss: () -> Unit,
    onSubmit: (password: String, username: String?, domain: String?) -> Unit,
) {
    var password by remember(displayName, resetKey) { mutableStateOf("") }
    var username by remember(displayName, initialUsername) { mutableStateOf(initialUsername.orEmpty()) }
    var domain by remember(displayName, initialDomain) { mutableStateOf(initialDomain.orEmpty()) }
    val canSubmit = password.isNotBlank() && (!usernameRequired || username.isNotBlank())
    val usernameFocus = remember { FocusRequester() }
    val domainFocus = remember { FocusRequester() }
    val passwordFocus = remember { FocusRequester() }
    val inputMode = LocalInputModeManager.current
    fun submit() {
        if (canSubmit) onSubmit(password, username.takeIf { it.isNotBlank() }, domain.takeIf { it.isNotBlank() })
    }
    LuminaConnectionDialog(
        title = stringResource(Res.string.auth_sign_in),
        onDismiss = onDismiss,
        footer = {
            OmarchyButton(
                onClick = ::submit,
                enabled = canSubmit,
                shape = RoundedCornerShape(4.dp),
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(stringResource(Res.string.connect))
            }
        },
    ) {
        Text(displayName, style = MaterialTheme.typography.titleSmall)
        Text(
            helpText,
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
            if (showUsername) {
                ConnectionFormField(
                    value = username,
                    onValueChange = { username = it },
                    label = stringResource(Res.string.field_username),
                    focusRequester = usernameFocus,
                    keyboardActions = KeyboardActions(
                        onNext = { if (showDomain) domainFocus.requestFocus() else passwordFocus.requestFocus() },
                    ),
                )
            }
            if (showDomain) {
                ConnectionFormField(
                    value = domain,
                    onValueChange = { domain = it },
                    label = stringResource(Res.string.field_domain_optional),
                    focusRequester = domainFocus,
                    keyboardActions = KeyboardActions(onNext = { passwordFocus.requestFocus() }),
                )
            }
            ConnectionPasswordField(password, { password = it }, passwordFocus, ::submit)
        }
        LaunchedEffect(displayName) {
            if (!prefersOnScreenKeyboard || inputMode.inputMode == InputMode.Keyboard) {
                // Focus order: the username comes first when it is shown and still blank,
                // otherwise the password — the first field that still needs input.
                if (showUsername && username.isBlank()) usernameFocus.requestFocus() else passwordFocus.requestFocus()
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
                    if (revealed) {
                        com.lumina.ui.components.home.OmarchyHomeIcons.EyeOff
                    } else {
                        com.lumina.ui.components.home.OmarchyHomeIcons.Eye
                    },
                    stringResource(if (revealed) Res.string.auth_hide_password else Res.string.auth_show_password),
                )
            }
        },
    )
}
