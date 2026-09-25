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
import com.lumina.connectivity.rdp.newRdpMachineId
import com.lumina.connectivity.util.parseProtocolComputerAddress
import com.lumina.domain.model.RdpMachine
import com.lumina.domain.model.SshTunnelConfig
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LuminaAddRdpMachineSheet(
    visible: Boolean,
    onDismiss: () -> Unit,
    onSave: (RdpMachine, password: String?) -> Unit,
    existing: RdpMachine? = null,
    onBack: (() -> Unit)? = null,
) {
    if (!visible) return
    val sshAccessLabel = stringResource(Res.string.rdp_sftp_title)

    var name by rememberSaveable(existing?.id, visible) { mutableStateOf(existing?.name.orEmpty()) }
    var host by rememberSaveable(existing?.id, visible) { mutableStateOf(existing?.host.orEmpty()) }
    var portText by rememberSaveable(existing?.id, visible) { mutableStateOf((existing?.port ?: 3389).toString()) }
    var username by rememberSaveable(existing?.id, visible) { mutableStateOf(existing?.username.orEmpty()) }
    var domain by rememberSaveable(existing?.id, visible) { mutableStateOf(existing?.domain.orEmpty()) }
    var password by remember(existing?.id, visible) { mutableStateOf("") }
    var wakeMacAddress by rememberSaveable(existing?.id, visible) { mutableStateOf(existing?.wakeMacAddress.orEmpty()) }
    var sshEnabled by rememberSaveable(existing?.id, visible) { mutableStateOf(existing?.sshTunnel != null) }
    var sshHost by rememberSaveable(existing?.id, visible) { mutableStateOf(existing?.sshTunnel?.host.orEmpty()) }
    var sshPortText by rememberSaveable(existing?.id, visible) { mutableStateOf((existing?.sshTunnel?.port ?: 22).toString()) }
    var sshUsername by rememberSaveable(existing?.id, visible) { mutableStateOf(existing?.sshTunnel?.username.orEmpty()) }
    var sshPassword by remember(existing?.id, visible) { mutableStateOf(existing?.sshTunnel?.password.orEmpty()) }
    var sshKeyPath by rememberSaveable(existing?.id, visible) { mutableStateOf(existing?.sshTunnel?.privateKeyPath.orEmpty()) }
    var advanced by remember(existing?.id) { mutableStateOf(existing != null) }
    var confirmDiscard by remember(existing?.id, visible) { mutableStateOf(false) }

    var discardGoesBack by remember(existing?.id, visible) { mutableStateOf(false) }

    val isDirty =
        name != existing?.name.orEmpty() ||
            host != existing?.host.orEmpty() ||
            portText != (existing?.port ?: 3389).toString() ||
            username != existing?.username.orEmpty() ||
            domain != existing?.domain.orEmpty() ||
            password.isNotEmpty() ||
            wakeMacAddress != existing?.wakeMacAddress.orEmpty() ||
            sshEnabled != (existing?.sshTunnel != null) ||
            sshHost != existing?.sshTunnel?.host.orEmpty() ||
            sshPortText != (existing?.sshTunnel?.port ?: 22).toString() ||
            sshUsername != existing?.sshTunnel?.username.orEmpty() ||
            sshPassword != existing?.sshTunnel?.password.orEmpty() ||
            sshKeyPath != existing?.sshTunnel?.privateKeyPath.orEmpty()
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
    val address by rememberUpdatedState(parseProtocolComputerAddress(host, "rdp", MachineEditorValidation.port(portText) ?: 3389))
    val addressInvalid = addressBlurred && host.isNotBlank() && address == null
    val port = MachineEditorValidation.port(portText)
    val sshPort by rememberUpdatedState(MachineEditorValidation.port(sshPortText))
    val canSave by rememberUpdatedState(
        MachineEditorValidation.canSaveRdp(
            host = host,
            username = username,
            portText = portText,
            sshEnabled = sshEnabled,
            sshHost = sshHost.ifBlank { address?.host.orEmpty() },
            sshUsername = sshUsername,
            sshPortText = sshPortText,
        ),
    )

    fun save() {
        addressBlurred = true
        if (!canSave) return

        val normalized = checkNotNull(address)
        val trimmedHost = normalized.host
        val sshTunnel =
            if (sshEnabled) {
                val sshTarget = sshHost.trim().ifBlank { trimmedHost }
                SshTunnelConfig(
                    host = sshTarget,
                    port = checkNotNull(sshPort),
                    username = sshUsername.trim(),
                    password = sshPassword.takeIf { it.isNotBlank() },
                    privateKeyPath = sshKeyPath.takeIf { it.isNotBlank() },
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
                name = name.trim().ifBlank { trimmedHost },
                host = trimmedHost,
                port = normalized.port,
                username = username.trim(),
                domain = domain.takeIf { it.isNotBlank() },
                wakeMacAddress = wakeMacAddress.takeIf { it.isNotBlank() },
                sshTunnel = sshTunnel,
            ),
            password.takeIf { it.isNotBlank() },
        )
    }
    LuminaConnectionDialog(
        title = stringResource(if (existing == null) Res.string.rdp_add_title else Res.string.rdp_edit_title),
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
            text = stringResource(Res.string.rdp_editor_description),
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
            placeholder = { Text(stringResource(Res.string.protocol_rdp_host_example)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().onFocusChanged {
                if (it.isFocused) {
                    addressHadFocus = true
                } else if (addressHadFocus) {
                    addressBlurred = true
                }
            },
        )
        ConnectionFormField(
            value = username,
            onValueChange = { username = it },
            label = stringResource(Res.string.field_username),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        ConnectionFormField(
            value = password,
            onSubmit = ::save,
            onValueChange = { password = it },
            label = stringResource(Res.string.field_password_optional),
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            modifier = Modifier.fillMaxWidth(),
        )

        OmarchyTextButton(onClick = { advanced = !advanced }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (advanced) stringResource(Res.string.protocol_hide_options) else stringResource(Res.string.protocol_options))
        }
        if (advanced) {
            ConnectionFormField(
                value = name,
                onValueChange = { name = it },
                label = stringResource(Res.string.field_name),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            ConnectionFormField(
                value = portText,
                onValueChange = { portText = it.filter { ch -> ch.isDigit() } },
                label = stringResource(Res.string.field_port),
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

            ConnectionFormField(
                value = domain,
                onValueChange = { domain = it },
                label = stringResource(Res.string.field_domain_optional),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = stringResource(Res.string.rdp_sftp_title), style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = stringResource(Res.string.rdp_sftp_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = sshEnabled,
                    onCheckedChange = { sshEnabled = it },
                    modifier = Modifier.semantics {
                        contentDescription =
                            sshAccessLabel
                    },
                )
            }

            if (sshEnabled) {
                ConnectionFormField(
                    value = sshHost,
                    onValueChange = { sshHost = it },
                    label = stringResource(Res.string.rdp_ssh_host),
                    placeholder = { Text(stringResource(Res.string.rdp_ssh_host_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                ConnectionFormField(
                    value = sshPortText,
                    onValueChange = { sshPortText = it.filter { ch -> ch.isDigit() } },
                    label = stringResource(Res.string.rdp_ssh_port),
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
                    label = stringResource(Res.string.rdp_ssh_username),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                ConnectionFormField(
                    value = sshPassword,
                    onValueChange = { sshPassword = it },
                    label = stringResource(Res.string.rdp_ssh_password),
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                ConnectionFormField(
                    value = sshKeyPath,
                    onValueChange = { sshKeyPath = it },
                    label = stringResource(Res.string.rdp_private_key_optional),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            ConnectionFormField(
                value = wakeMacAddress,
                onValueChange = { wakeMacAddress = it },
                label = stringResource(Res.string.rdp_wake_mac_optional),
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
