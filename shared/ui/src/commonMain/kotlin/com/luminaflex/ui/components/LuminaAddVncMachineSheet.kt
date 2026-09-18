package com.luminaflex.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material3.FilterChip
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
import com.luminaflex.domain.model.SshTunnelConfig
import com.luminaflex.domain.model.VncAuthMode
import com.luminaflex.domain.model.VncMachine

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LuminaAddVncMachineSheet(visible: Boolean, onDismiss: () -> Unit, onSave: (VncMachine) -> Unit, existing: VncMachine? = null) {
    if (!visible) return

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
    fun requestDismiss() {
        if (isDirty) confirmDiscard = true else onDismiss()
    }

    val port = MachineEditorValidation.port(portText)
    val sshPort = MachineEditorValidation.port(sshPortText)
    val canSave =
        MachineEditorValidation.canSaveVnc(
            host = host,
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
                    text = if (existing == null) "Add VNC computer" else "Edit VNC computer",
                    style = MaterialTheme.typography.headlineSmall,
                )
                Text(
                    text = "Add a computer with Screen Sharing or a VNC server enabled.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it },
                    label = { Text("Host") },
                    placeholder = { Text("mac.local or 192.168.1.10") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it.filter { ch -> ch.isDigit() } },
                    label = { Text("Port") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    isError = portText.isNotEmpty() && port == null,
                    supportingText = {
                        if (portText.isNotEmpty() && port == null) Text("Use a port from 1 to 65535")
                    },
                    modifier = Modifier.fillMaxWidth(),
                )

                Text(
                    text = "Authentication",
                    style = MaterialTheme.typography.titleSmall,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    VncAuthMode.entries.forEach { mode ->
                        FilterChip(
                            selected = authMode == mode,
                            onClick = { authMode = mode },
                            label = {
                                Text(
                                    when (mode) {
                                        VncAuthMode.AUTO -> "Auto"
                                        VncAuthMode.VNC_PASSWORD -> "VNC"
                                        VncAuthMode.MACOS_LOGIN -> "Mac login"
                                        VncAuthMode.NONE -> "None"
                                    },
                                )
                            },
                        )
                    }
                }
                if (authMode == VncAuthMode.MACOS_LOGIN || authMode == VncAuthMode.AUTO) {
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text("Username (optional)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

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
                            Text(text = "Use TLS (VeNCrypt)", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                text = "Encrypt the VNC connection when supported.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = useTls, onCheckedChange = { useTls = it })
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(text = "SSH tunnel", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                text = "Reach VNC through SSH and enable SFTP file transfer.",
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
                            label = { Text("SSH host") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = sshPortText,
                            onValueChange = { sshPortText = it.filter { ch -> ch.isDigit() } },
                            label = { Text("SSH port") },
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
                            label = { Text("SSH username") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = sshPassword,
                            onValueChange = { sshPassword = it },
                            label = { Text("SSH password") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = sshKeyPath,
                            onValueChange = { sshKeyPath = it },
                            label = { Text("Private key path (optional)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(text = "SSH for files only", style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    text = "Connect VNC direct; use SSH only for SFTP and image clipboard.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(checked = sshSidecarOnly, onCheckedChange = { sshSidecarOnly = it })
                        }
                    }

                    OutlinedTextField(
                        value = wakeMacAddress,
                        onValueChange = { wakeMacAddress = it },
                        label = { Text("Wake MAC (optional)") },
                        placeholder = { Text("aa:bb:cc:dd:ee:ff") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Button(
                    onClick = {
                        val sshTunnel =
                            if (sshEnabled) {
                                SshTunnelConfig(
                                    host = sshHost.trim(),
                                    port = checkNotNull(sshPort),
                                    username = sshUsername.trim(),
                                    password = sshPassword.takeIf { it.isNotBlank() },
                                    privateKeyPath = sshKeyPath.takeIf { it.isNotBlank() },
                                    remoteHost = if (sshSidecarOnly) host.trim() else "127.0.0.1",
                                    remotePort = checkNotNull(port),
                                    sidecarOnly = sshSidecarOnly,
                                )
                            } else {
                                null
                            }
                        onSave(
                            VncMachine(
                                id =
                                existing?.id ?: com.luminaflex.connectivity.vnc
                                    .newVncMachineId(),
                                name = name.trim().ifBlank { host.trim() },
                                host = host.trim(),
                                port = checkNotNull(port),
                                authMode = authMode,
                                username = username.takeIf { it.isNotBlank() },
                                useTls = useTls,
                                sshTunnel = sshTunnel,
                                wakeMacAddress = wakeMacAddress.takeIf { it.isNotBlank() },
                            ),
                        )
                    },
                    enabled = canSave,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (existing == null) "Save computer" else "Update computer")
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
