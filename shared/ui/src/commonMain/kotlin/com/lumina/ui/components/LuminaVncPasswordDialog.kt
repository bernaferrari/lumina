package com.lumina.ui.components

import androidx.compose.runtime.Composable
import com.lumina.domain.model.VncAuthMode
import com.lumina.ui.res.Res
import com.lumina.ui.res.auth_auto_help
import com.lumina.ui.res.auth_mac_help
import com.lumina.ui.res.auth_none_help
import com.lumina.ui.res.auth_rejected_mac_help
import com.lumina.ui.res.auth_rejected_vnc_help
import com.lumina.ui.res.auth_vnc_help
import org.jetbrains.compose.resources.stringResource

@Composable
fun LuminaVncPasswordDialog(
    visible: Boolean,
    displayName: String,
    authMode: VncAuthMode,
    initialUsername: String? = null,
    /** The last name and password were turned down. */
    rejected: Boolean = false,
    onDismiss: () -> Unit,
    onSubmit: (password: String, username: String?) -> Unit,
) {
    if (!visible) return
    // After a refusal the saved name may be the wrong half, so it can be corrected too.
    val needsUsername = authMode == VncAuthMode.MACOS_LOGIN ||
        (authMode == VncAuthMode.AUTO && (initialUsername.isNullOrBlank() || rejected))
    ProtocolCredentialsDialog(
        displayName = displayName,
        resetKey = authMode,
        helpText = stringResource(
            when {
                rejected && authMode != VncAuthMode.VNC_PASSWORD -> Res.string.auth_rejected_mac_help
                rejected -> Res.string.auth_rejected_vnc_help
                else -> when (authMode) {
                    VncAuthMode.MACOS_LOGIN -> Res.string.auth_mac_help
                    VncAuthMode.VNC_PASSWORD -> Res.string.auth_vnc_help
                    VncAuthMode.NONE -> Res.string.auth_none_help
                    VncAuthMode.AUTO -> Res.string.auth_auto_help
                }
            },
        ),
        showUsername = needsUsername,
        usernameRequired = needsUsername,
        showDomain = false,
        initialUsername = initialUsername,
        initialDomain = null,
        onDismiss = onDismiss,
        onSubmit = { password, username, _ -> onSubmit(password, username) },
    )
}
