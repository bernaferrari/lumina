package com.lumina.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.lumina.connectivity.util.ProtocolComputerAddress
import com.lumina.connectivity.util.parseProtocolComputerAddress
import com.lumina.domain.model.SshTunnelConfig
import com.lumina.ui.res.Res
import com.lumina.ui.res.protocol_computer_address
import com.lumina.ui.res.protocol_discard
import com.lumina.ui.res.protocol_discard_body
import com.lumina.ui.res.protocol_discard_title
import com.lumina.ui.res.protocol_hide_options
import com.lumina.ui.res.protocol_invalid_address
import com.lumina.ui.res.protocol_invalid_port
import com.lumina.ui.res.protocol_options
import org.jetbrains.compose.resources.stringResource

/**
 * Protocol-agnostic projection of the machine a [ProtocolMachineSheet] edits: everything the
 * shared sheet reads from `VncMachine`/`RdpMachine` without knowing the protocol.
 */
internal data class ProtocolMachineSnapshot(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val wakeMacAddress: String,
    val sshTunnel: SshTunnelConfig?,
)

/** The sheet's live field values, handed to the protocol-specific validation and save callbacks. */
internal data class ProtocolMachineDraft(
    val name: String,
    val host: String,
    val portText: String,
    val wakeMacAddress: String,
    val sshEnabled: Boolean,
    val sshHost: String,
    val sshPortText: String,
    val sshPort: Int?,
    val sshUsername: String,
    val sshPassword: String,
    val sshKeyPath: String,
    val sshSidecarOnly: Boolean,
    val address: ProtocolComputerAddress?,
)

/** Labels and flags that make up a protocol's field set, resolved before entering the sheet. */
internal data class ProtocolMachineSheetModel(
    /** Address scheme the computer field parses against ("vnc" or "rdp"). */
    val scheme: String,
    val defaultPort: Int,
    val description: String,
    val hostPlaceholder: String,
    val nameLabel: String,
    val portLabel: String,
    val wakeMacLabel: String,
    val wakeMacPlaceholder: String,
    val sshTitle: String,
    val sshHint: String,
    val sshHostLabel: String,
    val sshHostPlaceholder: String?,
    val sshPortLabel: String,
    val sshUsernameLabel: String,
    val sshPasswordLabel: String,
    val sshKeyPathLabel: String,
    /** Non-null only where SSH can run as a files-only sidecar (VNC); the toggle is hidden otherwise. */
    val filesOnlyTitle: String?,
    val filesOnlyHint: String?,
    /**
     * Protocol validation over the live draft. VNC requires a non-blank SSH host; RDP treats a
     * blank SSH host as "same computer as the address" (a tested feature kept as an explicit
     * policy rather than the old inline drift).
     */
    val canSave: (ProtocolMachineDraft) -> Boolean,
)

/** Receiver for the sheet's field slots; [submit] saves exactly like the footer button. */
internal class ProtocolMachineSlot(val submit: () -> Unit)

/**
 * One editor sheet for protocol machines. Owns every shared concern — address parsing, port
 * validation, the advanced section, the SSH tunnel fields, the discard flow, dirty tracking —
 * while the protocol wrappers supply their field set ([model]) and the fields that sit between
 * the shared ones ([ProtocolMachineSheetModel.canSave] decides saveability).
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ProtocolMachineSheet(
    existing: ProtocolMachineSnapshot?,
    title: String,
    saveLabel: String,
    model: ProtocolMachineSheetModel,
    primaryFields: (@Composable ProtocolMachineSlot.() -> Unit)? = null,
    advancedFields: (@Composable ProtocolMachineSlot.() -> Unit)? = null,
    isProtocolDirty: () -> Boolean = { false },
    onDismiss: () -> Unit,
    onSave: (ProtocolMachineDraft) -> Unit,
    onBack: (() -> Unit)? = null,
) {
    var name by rememberSaveable(existing?.id) { mutableStateOf(existing?.name.orEmpty()) }
    var host by rememberSaveable(existing?.id) { mutableStateOf(existing?.host.orEmpty()) }
    var portText by rememberSaveable(existing?.id) { mutableStateOf((existing?.port ?: model.defaultPort).toString()) }
    var wakeMacAddress by rememberSaveable(existing?.id) { mutableStateOf(existing?.wakeMacAddress.orEmpty()) }
    var sshEnabled by rememberSaveable(existing?.id) { mutableStateOf(existing?.sshTunnel != null) }
    var sshHost by rememberSaveable(existing?.id) { mutableStateOf(existing?.sshTunnel?.host.orEmpty()) }
    var sshPortText by rememberSaveable(existing?.id) { mutableStateOf((existing?.sshTunnel?.port ?: 22).toString()) }
    var sshUsername by rememberSaveable(existing?.id) { mutableStateOf(existing?.sshTunnel?.username.orEmpty()) }
    var sshPassword by remember(existing?.id) { mutableStateOf(existing?.sshTunnel?.password.orEmpty()) }
    var sshKeyPath by rememberSaveable(existing?.id) { mutableStateOf(existing?.sshTunnel?.privateKeyPath.orEmpty()) }
    var sshSidecarOnly by rememberSaveable(existing?.id) { mutableStateOf(existing?.sshTunnel?.sidecarOnly ?: false) }
    var advanced by remember(existing?.id) { mutableStateOf(existing != null) }
    var confirmDiscard by rememberSaveable(existing?.id) { mutableStateOf(false) }
    var discardGoesBack by rememberSaveable(existing?.id) { mutableStateOf(false) }

    val isDirty =
        name != existing?.name.orEmpty() ||
            host != existing?.host.orEmpty() ||
            portText != (existing?.port ?: model.defaultPort).toString() ||
            wakeMacAddress != existing?.wakeMacAddress.orEmpty() ||
            sshEnabled != (existing?.sshTunnel != null) ||
            sshHost != existing?.sshTunnel?.host.orEmpty() ||
            sshPortText != (existing?.sshTunnel?.port ?: 22).toString() ||
            sshUsername != existing?.sshTunnel?.username.orEmpty() ||
            sshPassword != existing?.sshTunnel?.password.orEmpty() ||
            sshKeyPath != existing?.sshTunnel?.privateKeyPath.orEmpty() ||
            sshSidecarOnly != (existing?.sshTunnel?.sidecarOnly ?: false) ||
            isProtocolDirty()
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
    val address by rememberUpdatedState(
        parseProtocolComputerAddress(host, model.scheme, MachineEditorValidation.port(portText) ?: model.defaultPort),
    )
    val addressInvalid = addressBlurred && host.isNotBlank() && address == null
    val port = MachineEditorValidation.port(portText)
    val sshPort by rememberUpdatedState(MachineEditorValidation.port(sshPortText))
    val draft =
        ProtocolMachineDraft(
            name = name,
            host = host,
            portText = portText,
            wakeMacAddress = wakeMacAddress,
            sshEnabled = sshEnabled,
            sshHost = sshHost,
            sshPortText = sshPortText,
            sshPort = sshPort,
            sshUsername = sshUsername,
            sshPassword = sshPassword,
            sshKeyPath = sshKeyPath,
            sshSidecarOnly = sshSidecarOnly,
            address = address,
        )
    val canSave by rememberUpdatedState(model.canSave(draft))

    fun save() {
        addressBlurred = true
        if (!canSave) return
        onSave(draft)
    }
    LuminaConnectionDialog(
        title = title,
        onDismiss = { requestDismiss() },
        onBack = onBack?.let { { requestDismiss(goBack = true) } },
        footer = {
            OmarchyButton(
                onClick = ::save,
                enabled = canSave,
                shape = RoundedCornerShape(4.dp),
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(saveLabel)
            }
        },
    ) {
        Text(
            text = model.description,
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
            placeholder = { Text(model.hostPlaceholder) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().onFocusChanged {
                if (it.isFocused) {
                    addressHadFocus = true
                } else if (addressHadFocus) {
                    addressBlurred = true
                }
            },
        )
        primaryFields?.invoke(ProtocolMachineSlot(::save))

        OmarchyTextButton(onClick = { advanced = !advanced }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (advanced) stringResource(Res.string.protocol_hide_options) else stringResource(Res.string.protocol_options))
        }
        if (advanced) {
            ConnectionFormField(
                value = name,
                onValueChange = { name = it },
                label = model.nameLabel,
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            ConnectionFormField(
                value = portText,
                onValueChange = { portText = it.filter { ch -> ch.isDigit() } },
                label = model.portLabel,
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
            advancedFields?.invoke(ProtocolMachineSlot(::save))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = model.sshTitle, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = model.sshHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = sshEnabled,
                    onCheckedChange = { sshEnabled = it },
                    modifier = Modifier.semantics {
                        contentDescription =
                            model.sshTitle
                    },
                )
            }

            if (sshEnabled) {
                ConnectionFormField(
                    value = sshHost,
                    onValueChange = { sshHost = it },
                    label = model.sshHostLabel,
                    placeholder = model.sshHostPlaceholder?.let { hint -> { Text(hint) } },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                ConnectionFormField(
                    value = sshPortText,
                    onValueChange = { sshPortText = it.filter { ch -> ch.isDigit() } },
                    label = model.sshPortLabel,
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
                    label = model.sshUsernameLabel,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                ConnectionFormField(
                    value = sshPassword,
                    onValueChange = { sshPassword = it },
                    label = model.sshPasswordLabel,
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                ConnectionFormField(
                    value = sshKeyPath,
                    onValueChange = { sshKeyPath = it },
                    label = model.sshKeyPathLabel,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (model.filesOnlyTitle != null && model.filesOnlyHint != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(text = model.filesOnlyTitle, style = MaterialTheme.typography.bodyLarge)
                            Text(
                                text = model.filesOnlyHint,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = sshSidecarOnly,
                            onCheckedChange = { sshSidecarOnly = it },
                            modifier = Modifier.semantics {
                                contentDescription =
                                    model.filesOnlyTitle
                            },
                        )
                    }
                }
            }

            ConnectionFormField(
                value = wakeMacAddress,
                onValueChange = { wakeMacAddress = it },
                label = model.wakeMacLabel,
                placeholder = { Text(model.wakeMacPlaceholder) },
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
