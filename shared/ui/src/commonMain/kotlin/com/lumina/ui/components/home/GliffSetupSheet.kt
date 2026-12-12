package com.lumina.ui.components.home

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.lumina.connectivity.util.parseProtocolComputerAddress
import com.lumina.domain.model.GliffProfile
import com.lumina.engine.platform.GliffHostKey
import com.lumina.engine.platform.GliffPlatform
import com.lumina.ui.components.ConnectionFormField
import com.lumina.ui.components.LuminaConnectionDialog
import com.lumina.ui.components.LuminaDialogText
import com.lumina.ui.components.OmarchyButton
import com.lumina.ui.components.modalAction
import com.lumina.ui.res.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun GliffSetupSheet(onDismiss: () -> Unit, saveOnly: Boolean = false, onSave: (GliffProfile, String) -> Unit) {
    var host by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    var username by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var softwareCapture by rememberSaveable { mutableStateOf(false) }
    var key by remember { mutableStateOf<GliffHostKey?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val address = remember(host) { parseProtocolComputerAddress(host, "gliff", 22) }
    LuminaConnectionDialog(
        title = stringResource(Res.string.add_gliff),
        onDismiss = onDismiss,
        busy = busy,
        footer = {
            OmarchyButton(
                onClick = {
                    val target = address ?: return@OmarchyButton
                    val verified = key
                    if (verified != null) {
                        onSave(
                            GliffProfile(
                                target.host,
                                target.port,
                                username.trim(),
                                verified.algorithm,
                                verified.fingerprint,
                                softwareCapture = softwareCapture,
                            ),
                            password,
                        )
                    } else {
                        busy = true
                        error = false
                        scope.launch {
                            try {
                                key = withContext(Dispatchers.IO) { GliffPlatform.probe(target.host, target.port) }
                            } catch (
                                cancelled: CancellationException,
                            ) {
                                throw cancelled
                            } catch (_: Exception) {
                                error = true
                            } finally {
                                busy = false
                            }
                        }
                    }
                },
                enabled = !busy && address != null && (key == null || (username.isNotBlank() && password.isNotEmpty())),
                modifier = Modifier.modalAction(),
            ) {
                Text(
                    stringResource(
                        if (busy) {
                            Res.string.gliff_checking
                        } else if (key ==
                            null
                        ) {
                            Res.string.gliff_review
                        } else if (saveOnly) {
                            Res.string.common_save
                        } else {
                            Res.string.connect
                        },
                    ),
                )
            }
        },
    ) {
        LuminaDialogText(stringResource(Res.string.gliff_host_help))
        ConnectionFormField(host, {
            host = it
            key = null
            error = false
        }, stringResource(Res.string.gliff_host), Modifier.fillMaxWidth(), enabled = !busy)
        ConnectionFormField(username, {
            username = it
        }, stringResource(Res.string.field_username), Modifier.fillMaxWidth(), enabled = !busy)
        ConnectionFormField(
            password,
            {
                password = it
            },
            stringResource(Res.string.gliff_password),
            Modifier.fillMaxWidth(),
            enabled = !busy,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        )
        com.lumina.ui.components.settings.LuminaSwitchRow(
            title = stringResource(Res.string.gliff_software_capture),
            description = stringResource(Res.string.gliff_software_capture_help),
            checked = softwareCapture,
            onCheckedChange = { softwareCapture = it },
            enabled = !busy,
        )
        if (error) Text(stringResource(Res.string.gliff_unavailable), color = MaterialTheme.colorScheme.error)
        key?.let {
            LuminaDialogText(stringResource(Res.string.gliff_fingerprint_help))
            MonoBlock(it.fingerprint)
        }
    }
}
