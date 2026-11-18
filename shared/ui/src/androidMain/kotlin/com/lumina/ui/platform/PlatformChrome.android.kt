package com.lumina.ui.platform

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import com.lumina.engine.security.CredentialRecovery
import com.lumina.ui.components.OmarchyAlertDialog
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.res.Res
import com.lumina.ui.res.credential_recovery_message
import com.lumina.ui.res.credential_recovery_title
import com.lumina.ui.res.done
import com.lumina.ui.security.LocalAppPrivacyLocked
import org.jetbrains.compose.resources.stringResource

@Composable
actual fun PlatformChrome() {
    val background = MaterialTheme.colorScheme.background
    CompanionSystemBars(background = background, darkIcons = background.luminance() > 0.5f)

    if (LocalAppPrivacyLocked.current) return
    val context = LocalContext.current.applicationContext
    val recovery = remember(context) { CredentialRecovery.notice(context) }
    val pairingReset by recovery.pending.collectAsState()
    if (pairingReset) {
        OmarchyAlertDialog(
            onDismissRequest = recovery::acknowledge,
            title = { Text(stringResource(Res.string.credential_recovery_title)) },
            text = { Text(stringResource(Res.string.credential_recovery_message)) },
            confirmButton = {
                OmarchyTextButton(onClick = recovery::acknowledge) { Text(stringResource(Res.string.done)) }
            },
        )
    } else {
        InterruptedReceivedSavesRecovery()
    }
}
