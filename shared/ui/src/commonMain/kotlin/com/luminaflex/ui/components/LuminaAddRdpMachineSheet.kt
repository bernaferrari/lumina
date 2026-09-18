package com.luminaflex.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.luminaflex.connectivity.rdp.newRdpMachineId
import com.luminaflex.domain.model.RdpMachine
import com.luminaflex.domain.model.SshTunnelConfig
import com.luminaflex.ui.res.*
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LuminaAddRdpMachineSheet(
    visible: Boolean,
    onDismiss: () -> Unit,
    onSave: (RdpMachine, password: String?) -> Unit,
    existing: RdpMachine? = null,
) {
    if (!visible) return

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
    fun requestDismiss() {
        if (isDirty) confirmDiscard = true else onDismiss()
    }

    val port = MachineEditorValidation.port(portText)
    val sshPort = MachineEditorValidation.port(sshPortText)
    val canSave =
        MachineEditorValidation.canSaveRdp(
            host = host,
            username = username,
            portText = portText,
            sshEnabled = sshEnabled,
            sshHost = sshHost,
            sshUsername = sshUsername,
            sshPortText = sshPortText,
        )

    ModalBottomSheet(
        onDismissRequest = ::requestDismiss,
    ) {
        Box(modifier = Modifier.fillMaxWidth().imePadding(), contentAlignment = Alignment.TopCenter) {
            Column(
                modifier =
                Modifier
                    .fillMaxWidth()
                    .widthIn(max = 720.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(if (existing == null) Res.string.rdp_add_title else Res.string.rdp_edit_title),
                    style = MaterialTheme.typography.headlineSmall,
                )
                Text(
                    text = stringResource(Res.string.rdp_editor_description),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(Res.string.field_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it },
                    label = { Text(stringResource(Res.string.field_host)) },
                    placeholder = { Text("pc.local or 192.168.1.20") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it.filter { ch -> ch.isDigit() } },
                    label = { Text(stringResource(Res.string.field_port)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    isError = portText.isNotEmpty() && port == null,
                    supportingText = {
                        if (portText.isNotEmpty() && port == null) Text("Use a port from 1 to 65535")
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text(stringResource(Res.string.field_username)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = domain,
                    onValueChange = { domain = it },
                    label = { Text(stringResource(Res.string.field_domain_optional)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text(stringResource(Res.string.field_password_optional)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )

                TextButton(onClick = { advanced = !advanced }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (advanced) "Hide connection options" else "Connection options")
                }
                if (advanced) {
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
                        Switch(checked = sshEnabled, onCheckedChange = { sshEnabled = it })
                    }

                    if (sshEnabled) {
                        OutlinedTextField(
                            value = sshHost,
                            onValueChange = { sshHost = it },
                            label = { Text(stringResource(Res.string.rdp_ssh_host)) },
                            placeholder = { Text(stringResource(Res.string.rdp_ssh_host_hint)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = sshPortText,
                            onValueChange = { sshPortText = it.filter { ch -> ch.isDigit() } },
                            label = { Text(stringResource(Res.string.rdp_ssh_port)) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            isError = sshPortText.isNotEmpty() && sshPort == null,
                            supportingText = {
                                if (sshPortText.isNotEmpty() && sshPort == null) Text("Use a port from 1 to 65535")
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = sshUsername,
                            onValueChange = { sshUsername = it },
                            label = { Text(stringResource(Res.string.rdp_ssh_username)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = sshPassword,
                            onValueChange = { sshPassword = it },
                            label = { Text(stringResource(Res.string.rdp_ssh_password)) },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = sshKeyPath,
                            onValueChange = { sshKeyPath = it },
                            label = { Text(stringResource(Res.string.rdp_private_key_optional)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    OutlinedTextField(
                        value = wakeMacAddress,
                        onValueChange = { wakeMacAddress = it },
                        label = { Text(stringResource(Res.string.rdp_wake_mac_optional)) },
                        placeholder = { Text("aa:bb:cc:dd:ee:ff") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Button(
                    onClick = {
                        val trimmedHost = host.trim()
                        val sshTunnel =
                            if (sshEnabled) {
                                val sshTarget = sshHost.trim()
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
                                port = checkNotNull(port),
                                username = username.trim(),
                                domain = domain.takeIf { it.isNotBlank() },
                                wakeMacAddress = wakeMacAddress.takeIf { it.isNotBlank() },
                                sshTunnel = sshTunnel,
                            ),
                            password.takeIf { it.isNotBlank() },
                        )
                    },
                    enabled = canSave,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(if (existing == null) Res.string.rdp_save else Res.string.rdp_update))
                }
            }
        }
    }
    LuminaExpressiveDialog(
        visible = confirmDiscard,
        onDismiss = { confirmDiscard = false },
        title = "Discard changes?",
        confirmLabel = "Discard",
        onConfirm = onDismiss,
    ) {
        Text("Your connection details have not been saved.")
    }
}
