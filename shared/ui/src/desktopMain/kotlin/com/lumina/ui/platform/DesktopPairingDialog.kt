package com.lumina.ui.platform

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lumina.domain.coroutines.suspendRunCatching
import com.lumina.ui.components.ConnectionFormField
import com.lumina.ui.components.LuminaConnectionDialog
import com.lumina.ui.components.OmarchyButton
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.res.Res
import com.lumina.ui.res.gliff_host
import com.lumina.ui.res.pio_file_saved
import com.lumina.ui.res.pio_save_pairing_file
import com.lumina.ui.res.platform_anyone_with_this_invitation_can_connect
import com.lumina.ui.res.platform_copy_invitation
import com.lumina.ui.res.platform_couldn_t_copy_an_invitation_check
import com.lumina.ui.res.platform_couldn_t_save_pairing_file
import com.lumina.ui.res.platform_invitation_copied
import com.lumina.ui.res.platform_on_the_other_device_choose_add
import com.lumina.ui.res.platform_pair_a_device
import com.lumina.ui.res.platform_save_as_file
import com.lumina.ui.res.session_preparing
import com.lumina.ui.res.ux_path_nearby
import com.lumina.ui.res.ux_path_tailscale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.nio.file.Files

@Composable
internal fun DesktopPairingDialog(
    tailscaleAddress: String?,
    port: Int,
    checkingTailscale: Boolean = false,
    onDismiss: () -> Unit,
) {
    val l10nPairADevice = stringResource(Res.string.platform_pair_a_device)
    val l10nCouldnTSavePairing = stringResource(Res.string.platform_couldn_t_save_pairing_file)
    val copyFailure = stringResource(Res.string.platform_couldn_t_copy_an_invitation_check)
    val l10nPreparing = stringResource(Res.string.session_preparing)
    val l10nCopyInvitation = stringResource(Res.string.platform_copy_invitation)
    val l10nOnTheOtherDevice = stringResource(Res.string.platform_on_the_other_device_choose_add)
    val l10nComputerAddress = stringResource(Res.string.gliff_host)
    val l10nAnyoneWithThisInvitation = stringResource(Res.string.platform_anyone_with_this_invitation_can_connect)
    val l10nSaveAsFile = stringResource(Res.string.platform_save_as_file)
    val fileSaved = stringResource(Res.string.pio_file_saved)
    val l10nInvitationCopied = stringResource(Res.string.platform_invitation_copied)
    // An empty edit is intentional too. Only untouched fields follow the host's network and port.
    var editedAddress by remember { mutableStateOf<String?>(null) }
    var localAddress by remember { mutableStateOf<String?>(null) }
    val automaticHost = tailscaleAddress ?: localAddress.takeUnless { checkingTailscale }
    val address = editedAddress ?: automaticHost?.let { pairingEndpoint(it, port) }.orEmpty()
    val addressLabel = when {
        editedAddress != null -> l10nComputerAddress
        tailscaleAddress != null -> stringResource(Res.string.ux_path_tailscale)
        checkingTailscale -> l10nPreparing
        localAddress != null -> stringResource(Res.string.ux_path_nearby)
        else -> l10nComputerAddress
    }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmation by remember(address) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(tailscaleAddress, checkingTailscale) {
        if (tailscaleAddress == null && !checkingTailscale && editedAddress == null) {
            localAddress = withContext(Dispatchers.IO) {
                suspendRunCatching {
                    NetworkInterface.getNetworkInterfaces().toList()
                        .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                        .flatMap { it.inetAddresses.toList() }
                        .filterIsInstance<Inet4Address>()
                        .firstOrNull { it.isSiteLocalAddress && !it.isLinkLocalAddress }?.hostAddress
                }.getOrNull()
            }
        }
    }
    LuminaConnectionDialog(
        title = l10nPairADevice,
        onDismiss = onDismiss,
        busy = busy,
        footer = {
            OmarchyButton(
                onClick = {
                    scope.launch {
                        busy = true
                        error = null
                        confirmation = null
                        try {
                            val payload = pairingClipboardText {
                                DesktopHostLauncher.current.exportPairing(address.trim(), it)
                            }
                            checkNotNull(payload) { copyFailure }
                            writeClipboardText(payload, sensitive = true)
                            confirmation = l10nInvitationCopied
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            error = failure.message ?: copyFailure
                        } finally {
                            busy = false
                        }
                    }
                },
                enabled = !busy && address.isNotBlank(),
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text(if (busy) l10nPreparing else l10nCopyInvitation) }
        },
    ) {
        com.lumina.ui.components.LuminaDialogText(
            l10nOnTheOtherDevice,
        )
        ConnectionFormField(address, {
            editedAddress = it
            confirmation = null
        }, addressLabel, enabled = !busy)
        com.lumina.ui.components.LuminaDialogText(l10nAnyoneWithThisInvitation)
        OmarchyTextButton(onClick = {
            scope.launch {
                busy = true
                error = null
                confirmation = null
                try {
                    choosePairingFile()?.let {
                        DesktopHostLauncher.current.exportPairing(address.trim(), it)
                        confirmation = fileSaved
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.message ?: l10nCouldnTSavePairing
                } finally {
                    busy = false
                }
            }
        }, enabled = !busy && address.isNotBlank()) { Text(l10nSaveAsFile) }
        confirmation?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

internal suspend fun pairingClipboardText(export: suspend (File) -> Unit): String? = withContext(Dispatchers.IO) {
    val directory = Files.createTempDirectory("lumina-pairing-").toFile()
    val output = File(directory, "pairing.json")
    try {
        export(output)
        // The host writes a line-terminated URI. Copy just the link so pasting never submits an extra line.
        output.readText().trimEnd().takeIf { it.isNotEmpty() }
    } finally {
        output.delete()
        directory.delete()
    }
}

private suspend fun choosePairingFile(): File? {
    val title = getString(Res.string.pio_save_pairing_file)
    return showSaveFileDialog("lumina-pairing.json", title)?.toFile()
}

private fun pairingEndpoint(host: String, port: Int): String =
    if (host.contains(':')) "[${host.removePrefix("[").removeSuffix("]") }]:$port" else "$host:$port"
