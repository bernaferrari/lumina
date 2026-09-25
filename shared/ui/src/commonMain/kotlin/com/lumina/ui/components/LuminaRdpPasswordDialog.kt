package com.lumina.ui.components

import androidx.compose.runtime.Composable
import com.lumina.ui.res.Res
import com.lumina.ui.res.auth_rdp_help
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
    ProtocolCredentialsDialog(
        displayName = displayName,
        resetKey = null,
        helpText = stringResource(Res.string.auth_rdp_help),
        showUsername = true,
        usernameRequired = true,
        showDomain = true,
        initialUsername = initialUsername,
        initialDomain = initialDomain,
        onDismiss = onDismiss,
        onSubmit = { password, username, domain -> onSubmit(password, username.orEmpty(), domain) },
    )
}
