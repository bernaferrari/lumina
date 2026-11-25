package com.lumina.ui.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.lumina.connectivity.rdp.newRdpMachineId
import com.lumina.domain.model.RdpMachine
import com.lumina.domain.model.SshTunnelConfig
import com.lumina.ui.res.Res
import com.lumina.ui.res.field_domain_optional
import com.lumina.ui.res.field_name
import com.lumina.ui.res.field_password_optional
import com.lumina.ui.res.field_port
import com.lumina.ui.res.field_username
import com.lumina.ui.res.protocol_mac_example
import com.lumina.ui.res.protocol_rdp_host_example
import com.lumina.ui.res.protocol_tls_fingerprint
import com.lumina.ui.res.rdp_add_title
import com.lumina.ui.res.rdp_edit_title
import com.lumina.ui.res.rdp_editor_description
import com.lumina.ui.res.rdp_private_key_optional
import com.lumina.ui.res.rdp_save
import com.lumina.ui.res.rdp_sftp_description
import com.lumina.ui.res.rdp_sftp_title
import com.lumina.ui.res.rdp_ssh_host
import com.lumina.ui.res.rdp_ssh_host_hint
import com.lumina.ui.res.rdp_ssh_password
import com.lumina.ui.res.rdp_ssh_port
import com.lumina.ui.res.rdp_ssh_username
import com.lumina.ui.res.rdp_tls_fingerprint_hint
import com.lumina.ui.res.rdp_update
import com.lumina.ui.res.rdp_wake_mac_optional
import org.jetbrains.compose.resources.stringResource

@Composable
fun LuminaAddRdpMachineSheet(
    visible: Boolean,
    onDismiss: () -> Unit,
    onSave: suspend (RdpMachine, password: String?) -> Unit,
    existing: RdpMachine? = null,
    onBack: (() -> Unit)? = null,
) {
    if (!visible) return
    val sshAccessLabel = stringResource(Res.string.rdp_sftp_title)

    var username by rememberSaveable(existing?.id, visible) { mutableStateOf(existing?.username.orEmpty()) }
    var domain by rememberSaveable(existing?.id, visible) { mutableStateOf(existing?.domain.orEmpty()) }
    var fingerprint by rememberSaveable(existing?.id, visible) { mutableStateOf(existing?.rdpTlsFingerprint.orEmpty()) }
    val normalizedFingerprint = fingerprint.trim().replace(":", "").lowercase()
    val invalidFingerprint = normalizedFingerprint.isNotEmpty() && !Regex("[0-9a-f]{64}").matches(normalizedFingerprint)
    var password by remember(existing?.id, visible) { mutableStateOf("") }

    ProtocolMachineSheet(
        existing = existing?.let {
            ProtocolMachineSnapshot(it.id, it.name, it.host, it.port, it.wakeMacAddress.orEmpty(), it.sshTunnel)
        },
        title = stringResource(if (existing == null) Res.string.rdp_add_title else Res.string.rdp_edit_title),
        saveLabel = stringResource(if (existing == null) Res.string.rdp_save else Res.string.rdp_update),
        model = ProtocolMachineSheetModel(
            scheme = "rdp",
            defaultPort = 3389,
            description = stringResource(Res.string.rdp_editor_description),
            hostPlaceholder = stringResource(Res.string.protocol_rdp_host_example),
            nameLabel = stringResource(Res.string.field_name),
            portLabel = stringResource(Res.string.field_port),
            wakeMacLabel = stringResource(Res.string.rdp_wake_mac_optional),
            wakeMacPlaceholder = stringResource(Res.string.protocol_mac_example),
            sshTitle = sshAccessLabel,
            sshHint = stringResource(Res.string.rdp_sftp_description),
            sshHostLabel = stringResource(Res.string.rdp_ssh_host),
            sshHostPlaceholder = stringResource(Res.string.rdp_ssh_host_hint),
            sshPortLabel = stringResource(Res.string.rdp_ssh_port),
            sshUsernameLabel = stringResource(Res.string.rdp_ssh_username),
            sshPasswordLabel = stringResource(Res.string.rdp_ssh_password),
            sshKeyPathLabel = stringResource(Res.string.rdp_private_key_optional),
            filesOnlyTitle = null,
            filesOnlyHint = null,
            canSave = { draft ->
                !invalidFingerprint &&
                    MachineEditorValidation.canSaveRdp(
                        host = draft.host,
                        username = username,
                        portText = draft.portText,
                        sshEnabled = draft.sshEnabled,
                        sshHost = draft.sshHost.ifBlank { draft.address?.host.orEmpty() },
                        sshUsername = draft.sshUsername,
                        sshPortText = draft.sshPortText,
                    )
            },
        ),
        primaryFields = {
            ConnectionFormField(
                value = username,
                onValueChange = { username = it },
                label = stringResource(Res.string.field_username),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            ConnectionFormField(
                value = password,
                onSubmit = { submit() },
                onValueChange = { password = it },
                label = stringResource(Res.string.field_password_optional),
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                modifier = Modifier.fillMaxWidth(),
            )
        },
        advancedFields = {
            ConnectionFormField(
                value = fingerprint,
                onValueChange = { fingerprint = it },
                label = stringResource(Res.string.protocol_tls_fingerprint),
                singleLine = true,
                isError = invalidFingerprint,
                supportingText = { FormFieldHint(stringResource(Res.string.rdp_tls_fingerprint_hint), isError = invalidFingerprint) },
                modifier = Modifier.fillMaxWidth(),
            )
            ConnectionFormField(
                value = domain,
                onValueChange = { domain = it },
                label = stringResource(Res.string.field_domain_optional),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        isProtocolDirty = {
            fingerprint != existing?.rdpTlsFingerprint.orEmpty() ||
                username != existing?.username.orEmpty() ||
                domain != existing?.domain.orEmpty() ||
                password.isNotEmpty()
        },
        onDismiss = onDismiss,
        onBack = onBack,
        onSave = { draft ->
            val normalized = checkNotNull(draft.address)
            val trimmedHost = normalized.host
            val sshTunnel =
                if (draft.sshEnabled) {
                    val sshTarget = draft.sshHost.trim().ifBlank { trimmedHost }
                    SshTunnelConfig(
                        host = sshTarget,
                        port = checkNotNull(draft.sshPort),
                        username = draft.sshUsername.trim(),
                        password = draft.sshPassword.takeIf { it.isNotBlank() },
                        privateKeyPath = draft.sshKeyPath.takeIf { it.isNotBlank() },
                        hostKeyFingerprint = draft.sshHostKeyFingerprint.takeIf { it.isNotEmpty() },
                        remoteHost = sshTarget,
                        remotePort = 22,
                        sidecarOnly = true,
                    )
                } else {
                    null
                }
            onSave(
                RdpMachine(
                    id = existing?.id ?: newRdpMachineId(),
                    name = draft.name.trim().ifBlank { trimmedHost },
                    host = trimmedHost,
                    port = normalized.port,
                    username = username.trim(),
                    domain = domain.takeIf { it.isNotBlank() },
                    rdpTlsFingerprint = normalizedFingerprint.takeIf { it.isNotEmpty() },
                    wakeMacAddress = draft.wakeMacAddress.takeIf { it.isNotBlank() },
                    sshTunnel = sshTunnel,
                ),
                password.takeIf { it.isNotBlank() },
            )
        },
    )
}
