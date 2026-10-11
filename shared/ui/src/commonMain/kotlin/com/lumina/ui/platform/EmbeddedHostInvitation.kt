package com.lumina.ui.platform

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lumina.connectivity.util.parseProtocolComputerAddress
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.repository.ConfigRepository
import com.lumina.engine.rust.RustEngineBridge
import com.lumina.ui.components.ConnectionFormField
import com.lumina.ui.components.LuminaConnectionDialog
import com.lumina.ui.components.LuminaDialogText
import com.lumina.ui.components.OmarchyButton
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.relay.RelayHostSessionWatcher
import com.lumina.ui.res.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import kotlin.io.encoding.Base64
import kotlin.time.Clock

/** Owner consent creates the native grant; routing data cannot create this authority. */
@Composable
internal fun EmbeddedHostInvitationButton(viewOnly: Boolean = false) {
    val configRepository: ConfigRepository = koinInject()
    val bridge: RustEngineBridge = koinInject()
    val watcher: RelayHostSessionWatcher = koinInject()
    val config by configRepository.observeConfig().collectAsState(initial = LuminaConfig())
    val relayError by watcher.lastError.collectAsState()
    var visible by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var copied by remember { mutableStateOf(false) }
    var address by remember { mutableStateOf("") }
    var allowControl by remember { mutableStateOf(!viewOnly) }
    val scope = rememberCoroutineScope()
    val relayId = config.connectivity.relayDeviceId?.takeIf { it.length == 9 && it.all { c -> c in '0'..'9' } }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OmarchyButton(onClick = {
            visible = true
            error = null
        }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(Res.string.ui_invite_a_viewer_b1f2a8)) }
        relayError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
    }
    if (!visible) return
    LuminaConnectionDialog(
        title = stringResource(Res.string.ui_invite_a_viewer_b1f2a8),
        onDismiss = { visible = false },
        busy = busy,
        footer = {
            OmarchyButton(
                enabled = !busy && (relayId != null || parseProtocolComputerAddress(address, "lumina", 4433) != null),
                modifier = Modifier.heightIn(min = 48.dp),
                onClick = {
                    scope.launch {
                        busy = true
                        error = null
                        copied = false
                        var invitationMayExist = false
                        var delivered = false
                        try {
                            val permissions = if (allowControl &&
                                !viewOnly
                            ) {
                                listOf("view", "input", "clipboard", "file_transfer")
                            } else {
                                listOf("view")
                            }
                            invitationMayExist = true
                            val nativeInvitation = withContext(Dispatchers.Default) { bridge.createHostInvitation(300, permissions) }
                            val link = buildEmbeddedHostInvitation(
                                nativeInvitation,
                                config.connectivity.relayDeviceName?.takeIf { it.isNotBlank() } ?: "Shared device",
                                address.trim().takeIf { it.isNotEmpty() },
                                relayId,
                                config.connectivity.relayUrl,
                                config.connectivity.relayDevicePassword,
                            )
                            writeClipboardText(link)
                            delivered = true
                            copied = true
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            error = "Couldn’t copy an invitation. Check that sharing is still on, then try again."
                        } finally {
                            if (invitationMayExist && !delivered) {
                                // Native work can finish just as the composition is cancelled.
                                // Complete retirement even when coroutine cancellation won delivery.
                                withContext(NonCancellable + Dispatchers.Default) { runCatching { bridge.revokeHostInvitation() } }
                            }
                            busy = false
                        }
                    }
                },
            ) { Text(if (busy) "Preparing…" else "Copy invitation") }
        },
    ) {
        LuminaDialogText(stringResource(Res.string.ui_on_the_other_device_choose_add_computer_address__584132))
        if (!viewOnly) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = !allowControl, onClick = { allowControl = false }, enabled = !busy)
                OmarchyTextButton(onClick = {
                    allowControl = false
                }, enabled = !busy) { Text(stringResource(Res.string.ui_view_only_9b4c6c)) }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = allowControl, onClick = { allowControl = true }, enabled = !busy)
                OmarchyTextButton(onClick = {
                    allowControl = true
                }, enabled = !busy) { Text(stringResource(Res.string.ui_control_clipboard_and_files_77541f)) }
            }
        }
        if (relayId == null) {
            ConnectionFormField(address, {
                address = it
                copied = false
            }, "This device’s address", enabled = !busy)
        }
        LuminaDialogText(stringResource(Res.string.ui_anyone_with_this_private_invitation_can_connect__14943b))
        OmarchyTextButton(onClick = {
            scope.launch {
                runCatching { withContext(Dispatchers.Default) { bridge.revokeHostInvitation() } }.fold(
                    onSuccess = {
                        copied = false
                        error = null
                    },
                    onFailure = { error = "Couldn’t revoke access. Stop sharing to disconnect everyone." },
                )
            }
        }, enabled = !busy) { Text(stringResource(Res.string.ui_revoke_access_ab292d)) }
        if (copied) {
            Text(
                stringResource(Res.string.ui_invitation_copied_send_it_privately_a80c0c),
                color = MaterialTheme.colorScheme.primary,
            )
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

@Serializable
private data class NativeHostInvitation(
    val deviceId: String,
    val credential: String,
    val certificate: String,
    val permissions: Set<String>,
    val expiresAtEpochMs: Long,
)

internal fun buildEmbeddedHostInvitation(
    nativeJson: String,
    name: String,
    address: String?,
    relayDeviceId: String?,
    relayUrl: String?,
    relayRoutingPassword: String?,
): String {
    require(nativeJson.length <= 12_000)
    val displayName = name.trim().also { require(it.length in 1..128 && it.none { c -> c.isISOControl() }) }
    val native = Json.decodeFromString<NativeHostInvitation>(nativeJson)
    require(native.deviceId !in setOf("legacy", "anonymous") && native.deviceId.isNotBlank())
    require(native.credential.length in 32..512 && native.certificate.length in 64..8192)
    require(native.expiresAtEpochMs > Clock.System.now().toEpochMilliseconds()) { "Invitation expired. Create a new invitation." }
    require("view" in native.permissions && native.permissions.all { it in setOf("view", "input", "clipboard", "file_transfer") })
    require(
        address?.let {
            parseProtocolComputerAddress(it, "lumina", 4433) != null
        } ?: (relayDeviceId != null),
    ) { "Enter this device’s network address." }
    require(relayDeviceId == null || (relayDeviceId.length == 9 && relayDeviceId.all { it in '0'..'9' }))
    require(relayRoutingPassword == null || relayRoutingPassword != native.credential)
    val fields = linkedMapOf(
        "version" to JsonPrimitive(1),
        "name" to JsonPrimitive(displayName),
        "deviceId" to JsonPrimitive(native.deviceId),
        "credential" to JsonPrimitive(native.credential),
        "certificate" to JsonPrimitive(native.certificate),
        "permissions" to Json.parseToJsonElement(Json.encodeToString(native.permissions)),
        "expiresAtEpochMs" to JsonPrimitive(native.expiresAtEpochMs),
    )
    address?.let { fields["address"] = JsonPrimitive(it) }
    relayDeviceId?.let { fields["relayDeviceId"] = JsonPrimitive(it) }
    relayUrl?.let { fields["relayUrl"] = JsonPrimitive(it) }
    relayRoutingPassword?.let { fields["relayRoutingPassword"] = JsonPrimitive(it) }
    return "lumina://host?data=${Base64.UrlSafe.encode(JsonObject(fields).toString().encodeToByteArray()).trimEnd('=')}"
}
