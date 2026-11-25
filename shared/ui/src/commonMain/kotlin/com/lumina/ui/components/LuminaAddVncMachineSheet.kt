package com.lumina.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lumina.connectivity.util.parseProtocolComputerAddress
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
import com.lumina.ui.res.protocol_ssh_destination
import com.lumina.ui.res.protocol_ssh_hint
import com.lumina.ui.res.protocol_ssh_host
import com.lumina.ui.res.protocol_ssh_password
import com.lumina.ui.res.protocol_ssh_port
import com.lumina.ui.res.protocol_ssh_username
import com.lumina.ui.res.protocol_tls
import com.lumina.ui.res.protocol_tls_fingerprint
import com.lumina.ui.res.protocol_tls_fingerprint_hint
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
    onSave: suspend (VncMachine) -> Unit,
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

    var tlsFingerprint by rememberSaveable(existing?.id, visible) { mutableStateOf(existing?.vncTlsFingerprint.orEmpty()) }
    val savedDestination = existing?.sshTunnel?.let { tunnel ->
        when {
            tunnel.remotePort != existing.port ->
                "${if (':' in tunnel.remoteHost) {
                    "[${tunnel.remoteHost.removeSurrounding(
                        "[",
                        "]",
                    )}]"
                } else {
                    tunnel.remoteHost
                }}:${tunnel.remotePort}"
            tunnel.remoteHost != "127.0.0.1" -> tunnel.remoteHost
            else -> ""
        }
    }.orEmpty()
    var sshDestination by rememberSaveable(existing?.id, visible) { mutableStateOf(savedDestination) }
    val destinationText = sshDestination.ifBlank { "127.0.0.1" }
    val validDestination = parseProtocolComputerAddress(destinationText, "vnc", 5900) != null
    val normalizedFingerprint = tlsFingerprint.trim().replace(":", "").lowercase()
    val badFingerprint = normalizedFingerprint.isNotEmpty() && !vncTlsFingerprintFormat.matches(normalizedFingerprint)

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
                (!useTls || !badFingerprint) &&
                    (!draft.sshEnabled || draft.sshSidecarOnly || validDestination) &&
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

            com.lumina.ui.components.settings.LuminaSwitchRow(
                title = tlsLabel,
                description = stringResource(Res.string.protocol_tls_hint),
                checked = useTls,
                onCheckedChange = { useTls = it },
            )
            if (useTls) {
                ConnectionFormField(
                    value = tlsFingerprint,
                    onValueChange = { tlsFingerprint = it },
                    label = stringResource(Res.string.protocol_tls_fingerprint),
                    singleLine = true,
                    isError = badFingerprint,
                    supportingText = { FormFieldHint(stringResource(Res.string.protocol_tls_fingerprint_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        sshFields = {
            ConnectionFormField(
                value = sshDestination,
                onValueChange = { sshDestination = it },
                label = stringResource(Res.string.protocol_ssh_destination),
                placeholder = { Text("127.0.0.1") },
                isError = !validDestination,
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        isProtocolDirty = {
            authMode != (existing?.authMode ?: VncAuthMode.AUTO) ||
                username != existing?.username.orEmpty() ||
                useTls != (existing?.useTls ?: false) ||
                tlsFingerprint != existing?.vncTlsFingerprint.orEmpty() ||
                sshDestination != savedDestination
        },
        onDismiss = onDismiss,
        onBack = onBack,
        onSave = { draft ->
            val normalized = checkNotNull(draft.address)
            val sshTunnel =
                if (draft.sshEnabled) {
                    val destination = if (draft.sshSidecarOnly) {
                        normalized
                    } else {
                        checkNotNull(parseProtocolComputerAddress(destinationText, "vnc", normalized.port))
                    }
                    SshTunnelConfig(
                        host = draft.sshHost.trim(),
                        port = checkNotNull(draft.sshPort),
                        username = draft.sshUsername.trim(),
                        password = draft.sshPassword.takeIf { it.isNotBlank() },
                        privateKeyPath = draft.sshKeyPath.takeIf { it.isNotBlank() },
                        hostKeyFingerprint = draft.sshHostKeyFingerprint.takeIf { it.isNotEmpty() },
                        remoteHost = destination.host,
                        remotePort = destination.port,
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
                    vncTlsFingerprint = normalizedFingerprint.takeIf { useTls && it.isNotEmpty() },
                    sshTunnel = sshTunnel,
                    wakeMacAddress = draft.wakeMacAddress.takeIf { it.isNotBlank() },
                ),
            )
        },
    )
}

private val vncTlsFingerprintFormat = Regex("[0-9a-f]{64}")
