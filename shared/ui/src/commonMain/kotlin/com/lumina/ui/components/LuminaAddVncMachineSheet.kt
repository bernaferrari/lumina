package com.lumina.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.lumina.connectivity.vnc.newVncMachineId
import com.lumina.domain.model.SshTunnelConfig
import com.lumina.domain.model.VncAuthMode
import com.lumina.domain.model.VncMachine
import com.lumina.ui.res.Res
import com.lumina.ui.res.protocol_auth_auto
import com.lumina.ui.res.protocol_auth_mac
import com.lumina.ui.res.protocol_auth_none
import com.lumina.ui.res.protocol_auth_password
import com.lumina.ui.res.protocol_authentication
import com.lumina.ui.res.protocol_files_only
import com.lumina.ui.res.protocol_files_only_hint
import com.lumina.ui.res.protocol_key_path
import com.lumina.ui.res.protocol_mac_example
import com.lumina.ui.res.protocol_name
import com.lumina.ui.res.protocol_port
import com.lumina.ui.res.protocol_ssh
import com.lumina.ui.res.protocol_ssh_hint
import com.lumina.ui.res.protocol_ssh_host
import com.lumina.ui.res.protocol_ssh_password
import com.lumina.ui.res.protocol_ssh_port
import com.lumina.ui.res.protocol_ssh_username
import com.lumina.ui.res.protocol_tls
import com.lumina.ui.res.protocol_tls_hint
import com.lumina.ui.res.protocol_username_optional
import com.lumina.ui.res.protocol_vnc_add
import com.lumina.ui.res.protocol_vnc_description
import com.lumina.ui.res.protocol_vnc_edit
import com.lumina.ui.res.protocol_vnc_host_example
import com.lumina.ui.res.protocol_wake_mac
import com.lumina.ui.res.rdp_save
import com.lumina.ui.res.rdp_update
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LuminaAddVncMachineSheet(
    visible: Boolean,
    onDismiss: () -> Unit,
    onSave: (VncMachine) -> Unit,
    existing: VncMachine? = null,
    onBack: (() -> Unit)? = null,
) {
    if (!visible) return
    val tlsLabel = stringResource(Res.string.protocol_tls)
    val sshLabel = stringResource(Res.string.protocol_ssh)
    val filesLabel = stringResource(Res.string.protocol_files_only)

    var authMode by rememberSaveable(existing?.id, visible) { mutableStateOf(existing?.authMode ?: VncAuthMode.AUTO) }
    var username by rememberSaveable(existing?.id, visible) { mutableStateOf(existing?.username.orEmpty()) }
    var useTls by rememberSaveable(existing?.id, visible) { mutableStateOf(existing?.useTls ?: false) }

    ProtocolMachineSheet(
        existing = existing?.let {
            ProtocolMachineSnapshot(it.id, it.name, it.host, it.port, it.wakeMacAddress.orEmpty(), it.sshTunnel)
        },
        title = stringResource(if (existing == null) Res.string.protocol_vnc_add else Res.string.protocol_vnc_edit),
        saveLabel = stringResource(if (existing == null) Res.string.rdp_save else Res.string.rdp_update),
        model = ProtocolMachineSheetModel(
            scheme = "vnc",
            defaultPort = 5900,
            description = stringResource(Res.string.protocol_vnc_description),
            hostPlaceholder = stringResource(Res.string.protocol_vnc_host_example),
            nameLabel = stringResource(Res.string.protocol_name),
            portLabel = stringResource(Res.string.protocol_port),
            wakeMacLabel = stringResource(Res.string.protocol_wake_mac),
            wakeMacPlaceholder = stringResource(Res.string.protocol_mac_example),
            sshTitle = sshLabel,
            sshHint = stringResource(Res.string.protocol_ssh_hint),
            sshHostLabel = stringResource(Res.string.protocol_ssh_host),
            sshHostPlaceholder = null,
            sshPortLabel = stringResource(Res.string.protocol_ssh_port),
            sshUsernameLabel = stringResource(Res.string.protocol_ssh_username),
            sshPasswordLabel = stringResource(Res.string.protocol_ssh_password),
            sshKeyPathLabel = stringResource(Res.string.protocol_key_path),
            filesOnlyTitle = filesLabel,
            filesOnlyHint = stringResource(Res.string.protocol_files_only_hint),
            canSave = { draft ->
                MachineEditorValidation.canSaveVnc(
                    host = draft.host,
                    portText = draft.portText,
                    sshEnabled = draft.sshEnabled,
                    sshHost = draft.sshHost,
                    sshUsername = draft.sshUsername,
                    sshPortText = draft.sshPortText,
                )
            },
        ),
        advancedFields = {
            Text(
                text = stringResource(Res.string.protocol_authentication),
                style = MaterialTheme.typography.titleSmall,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                VncAuthMode.entries.forEach { mode ->
                    LuminaChip(
                        selected = authMode == mode,
                        onClick = { authMode = mode },
                        label = when (mode) {
                            VncAuthMode.AUTO -> stringResource(Res.string.protocol_auth_auto)
                            VncAuthMode.VNC_PASSWORD -> stringResource(Res.string.protocol_auth_password)
                            VncAuthMode.MACOS_LOGIN -> stringResource(Res.string.protocol_auth_mac)
                            VncAuthMode.NONE -> stringResource(Res.string.protocol_auth_none)
                        },
                    )
                }
            }
            if (authMode == VncAuthMode.MACOS_LOGIN || authMode == VncAuthMode.AUTO) {
                ConnectionFormField(
                    value = username,
                    onValueChange = { username = it },
                    label = stringResource(Res.string.protocol_username_optional),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = tlsLabel, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = stringResource(Res.string.protocol_tls_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = useTls,
                    onCheckedChange = { useTls = it },
                    modifier = Modifier.semantics {
                        contentDescription =
                            tlsLabel
                    },
                )
            }
        },
        isProtocolDirty = {
            authMode != (existing?.authMode ?: VncAuthMode.AUTO) ||
                username != existing?.username.orEmpty() ||
                useTls != (existing?.useTls ?: false)
        },
        onDismiss = onDismiss,
        onBack = onBack,
        onSave = { draft ->
            val normalized = checkNotNull(draft.address)
            val sshTunnel =
                if (draft.sshEnabled) {
                    SshTunnelConfig(
                        host = draft.sshHost.trim(),
                        port = checkNotNull(draft.sshPort),
                        username = draft.sshUsername.trim(),
                        password = draft.sshPassword.takeIf { it.isNotBlank() },
                        privateKeyPath = draft.sshKeyPath.takeIf { it.isNotBlank() },
                        remoteHost = if (draft.sshSidecarOnly) normalized.host else "127.0.0.1",
                        remotePort = normalized.port,
                        sidecarOnly = draft.sshSidecarOnly,
                    )
                } else {
                    null
                }
            onSave(
                VncMachine(
                    id = existing?.id ?: newVncMachineId(),
                    name = draft.name.trim().ifBlank { normalized.host },
                    host = normalized.host,
                    port = normalized.port,
                    authMode = authMode,
                    username = username.takeIf { it.isNotBlank() },
                    useTls = useTls,
                    sshTunnel = sshTunnel,
                    wakeMacAddress = draft.wakeMacAddress.takeIf { it.isNotBlank() },
                ),
            )
        },
    )
}
