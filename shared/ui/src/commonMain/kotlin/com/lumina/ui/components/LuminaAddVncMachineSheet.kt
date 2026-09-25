package com.lumina.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.lumina.connectivity.util.parseProtocolComputerAddress
import com.lumina.domain.model.SshTunnelConfig
import com.lumina.domain.model.VncAuthMode
import com.lumina.domain.model.VncMachine
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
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

    var name by rememberSaveable(existing?.id, visible) { mutableStateOf(existing?.name.orEmpty()) }
    var host by rememberSaveable(existing?.id, visible) { mutableStateOf(existing?.host.orEmpty()) }
    var portText by rememberSaveable(existing?.id, visible) { mutableStateOf((existing?.port ?: 5900).toString()) }
    var authMode by rememberSaveable(existing?.id, visible) { mutableStateOf(existing?.authMode ?: VncAuthMode.AUTO) }
    var username by rememberSaveable(existing?.id, visible) { mutableStateOf(existing?.username.orEmpty()) }
    var useTls by rememberSaveable(existing?.id, visible) { mutableStateOf(existing?.useTls ?: false) }
    var sshEnabled by rememberSaveable(existing?.id, visible) { mutableStateOf(existing?.sshTunnel != null) }
    var sshHost by rememberSaveable(existing?.id, visible) { mutableStateOf(existing?.sshTunnel?.host.orEmpty()) }
    var sshPortText by rememberSaveable(existing?.id, visible) { mutableStateOf((existing?.sshTunnel?.port ?: 22).toString()) }
    var sshUsername by rememberSaveable(existing?.id, visible) { mutableStateOf(existing?.sshTunnel?.username.orEmpty()) }
    var sshPassword by remember(existing?.id, visible) { mutableStateOf(existing?.sshTunnel?.password.orEmpty()) }
    var sshKeyPath by rememberSaveable(existing?.id, visible) { mutableStateOf(existing?.sshTunnel?.privateKeyPath.orEmpty()) }
    var sshSidecarOnly by rememberSaveable(existing?.id, visible) { mutableStateOf(existing?.sshTunnel?.sidecarOnly ?: false) }
    var wakeMacAddress by rememberSaveable(existing?.id, visible) { mutableStateOf(existing?.wakeMacAddress.orEmpty()) }
    var advanced by remember(existing?.id) { mutableStateOf(existing != null) }
    var confirmDiscard by remember(existing?.id, visible) { mutableStateOf(false) }

    var discardGoesBack by remember(existing?.id, visible) { mutableStateOf(false) }

    val isDirty =
        name != existing?.name.orEmpty() ||
            host != existing?.host.orEmpty() ||
            portText != (existing?.port ?: 5900).toString() ||
            authMode != (existing?.authMode ?: VncAuthMode.AUTO) ||
            username != existing?.username.orEmpty() ||
            useTls != (existing?.useTls ?: false) ||
            sshEnabled != (existing?.sshTunnel != null) ||
            sshHost != existing?.sshTunnel?.host.orEmpty() ||
            sshPortText != (existing?.sshTunnel?.port ?: 22).toString() ||
            sshUsername != existing?.sshTunnel?.username.orEmpty() ||
            sshPassword != existing?.sshTunnel?.password.orEmpty() ||
            sshKeyPath != existing?.sshTunnel?.privateKeyPath.orEmpty() ||
            sshSidecarOnly != (existing?.sshTunnel?.sidecarOnly ?: false) ||
            wakeMacAddress != existing?.wakeMacAddress.orEmpty()
    fun requestDismiss(goBack: Boolean = false) {
        if (isDirty) {
            discardGoesBack = goBack
            confirmDiscard = true
        } else {
            if (goBack) onBack?.invoke() else onDismiss()
        }
    }

    var addressHadFocus by remember { mutableStateOf(false) }
    var addressBlurred by remember { mutableStateOf(false) }
    // Read through state so a submit wired up in an earlier composition still validates the current form.
    val address by rememberUpdatedState(parseProtocolComputerAddress(host, "vnc", MachineEditorValidation.port(portText) ?: 5900))
    val addressInvalid = addressBlurred && host.isNotBlank() && address == null
    val port = MachineEditorValidation.port(portText)
    val sshPort by rememberUpdatedState(MachineEditorValidation.port(sshPortText))
    val canSave by rememberUpdatedState(
        MachineEditorValidation.canSaveVnc(
            host = host,
            portText = portText,
            sshEnabled = sshEnabled,
            sshHost = sshHost,
            sshUsername = sshUsername,
            sshPortText = sshPortText,
        ),
    )

    fun save() {
        addressBlurred = true
        if (!canSave) return

        val normalized = checkNotNull(address)
        val sshTunnel =
            if (sshEnabled) {
                SshTunnelConfig(
                    host = sshHost.trim(),
                    port = checkNotNull(sshPort),
                    username = sshUsername.trim(),
                    password = sshPassword.takeIf { it.isNotBlank() },
                    privateKeyPath = sshKeyPath.takeIf { it.isNotBlank() },
                    remoteHost = if (sshSidecarOnly) normalized.host else "127.0.0.1",
                    remotePort = normalized.port,
                    sidecarOnly = sshSidecarOnly,
                )
            } else {
                null
            }
        onSave(
            VncMachine(
                id =
                existing?.id ?: com.lumina.connectivity.vnc
                    .newVncMachineId(),
                name = name.trim().ifBlank { normalized.host },
                host = normalized.host,
                port = normalized.port,
                authMode = authMode,
                username = username.takeIf { it.isNotBlank() },
                useTls = useTls,
                sshTunnel = sshTunnel,
                wakeMacAddress = wakeMacAddress.takeIf { it.isNotBlank() },
            ),
        )
    }
    LuminaConnectionDialog(
        title = stringResource(if (existing == null) Res.string.protocol_vnc_add else Res.string.protocol_vnc_edit),
        onDismiss = { requestDismiss() },
        onBack = onBack?.let { { requestDismiss(goBack = true) } },
        footer = {
            OmarchyButton(
                onClick = ::save,
                enabled = canSave,
                shape = RoundedCornerShape(4.dp),
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(stringResource(if (existing == null) Res.string.rdp_save else Res.string.rdp_update))
            }
        },
    ) {
        Text(
            text = stringResource(Res.string.protocol_vnc_description),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        ConnectionFormField(
            autoFocus = true,
            value = host,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
            onSubmit = ::save,
            onValueChange = { host = it },
            isError = addressInvalid,
            supportingText = { if (addressInvalid) FormFieldHint(stringResource(Res.string.protocol_invalid_address), isError = true) },
            label = stringResource(Res.string.protocol_computer_address),
            placeholder = { Text(stringResource(Res.string.protocol_vnc_host_example)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().onFocusChanged {
                if (it.isFocused) {
                    addressHadFocus = true
                } else if (addressHadFocus) {
                    addressBlurred = true
                }
            },
        )

        OmarchyTextButton(onClick = { advanced = !advanced }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (advanced) stringResource(Res.string.protocol_hide_options) else stringResource(Res.string.protocol_options))
        }
        if (advanced) {
            ConnectionFormField(
                value = name,
                onValueChange = { name = it },
                label = stringResource(Res.string.protocol_name),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            ConnectionFormField(
                value = portText,
                onValueChange = { portText = it.filter { ch -> ch.isDigit() } },
                label = stringResource(Res.string.protocol_port),
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                isError = portText.isNotEmpty() && port == null,
                supportingText = {
                    if (portText.isNotEmpty() &&
                        port == null
                    ) {
                        FormFieldHint(stringResource(Res.string.protocol_invalid_port), isError = true)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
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
                    Text(text = stringResource(Res.string.protocol_tls), style = MaterialTheme.typography.bodyLarge)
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

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = stringResource(Res.string.protocol_ssh), style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = stringResource(Res.string.protocol_ssh_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = sshEnabled,
                    onCheckedChange = { sshEnabled = it },
                    modifier = Modifier.semantics {
                        contentDescription =
                            sshLabel
                    },
                )
            }

            if (sshEnabled) {
                ConnectionFormField(
                    value = sshHost,
                    onValueChange = { sshHost = it },
                    label = stringResource(Res.string.protocol_ssh_host),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                ConnectionFormField(
                    value = sshPortText,
                    onValueChange = { sshPortText = it.filter { ch -> ch.isDigit() } },
                    label = stringResource(Res.string.protocol_ssh_port),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    isError = sshPortText.isNotEmpty() && sshPort == null,
                    supportingText = {
                        if (sshPortText.isNotEmpty() &&
                            sshPort == null
                        ) {
                            FormFieldHint(stringResource(Res.string.protocol_invalid_port), isError = true)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                ConnectionFormField(
                    value = sshUsername,
                    onValueChange = { sshUsername = it },
                    label = stringResource(Res.string.protocol_ssh_username),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                ConnectionFormField(
                    value = sshPassword,
                    onValueChange = { sshPassword = it },
                    label = stringResource(Res.string.protocol_ssh_password),
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                ConnectionFormField(
                    value = sshKeyPath,
                    onValueChange = { sshKeyPath = it },
                    label = stringResource(Res.string.protocol_key_path),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = stringResource(Res.string.protocol_files_only), style = MaterialTheme.typography.bodyLarge)
                        Text(
                            text = stringResource(Res.string.protocol_files_only_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = sshSidecarOnly,
                        onCheckedChange = { sshSidecarOnly = it },
                        modifier = Modifier.semantics {
                            contentDescription =
                                filesLabel
                        },
                    )
                }
            }

            ConnectionFormField(
                value = wakeMacAddress,
                onValueChange = { wakeMacAddress = it },
                label = stringResource(Res.string.protocol_wake_mac),
                placeholder = { Text(stringResource(Res.string.protocol_mac_example)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
    LuminaExpressiveDialog(
        visible = confirmDiscard,
        onDismiss = { confirmDiscard = false },
        title = stringResource(Res.string.protocol_discard_title),
        confirmLabel = stringResource(Res.string.protocol_discard),
        onConfirm = {
            confirmDiscard = false
            if (discardGoesBack) onBack?.invoke() else onDismiss()
        },
    ) {
        Text(stringResource(Res.string.protocol_discard_body))
    }
}
