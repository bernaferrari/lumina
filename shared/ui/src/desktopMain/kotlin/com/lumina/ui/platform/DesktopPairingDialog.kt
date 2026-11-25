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
import com.lumina.ui.res.pio_save_pairing_file
import com.lumina.ui.res.platform_anyone_with_this_invitation_can_connect
import com.lumina.ui.res.platform_computer_address
import com.lumina.ui.res.platform_copy_invitation
import com.lumina.ui.res.platform_couldn_t_save_pairing_file
import com.lumina.ui.res.platform_invitation_copied
import com.lumina.ui.res.platform_on_the_other_device_choose_add
import com.lumina.ui.res.platform_pair_a_device
import com.lumina.ui.res.platform_preparing
import com.lumina.ui.res.platform_save_as_file
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import java.awt.EventQueue
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.nio.file.Files
import kotlin.coroutines.resume

@Composable
internal fun DesktopPairingDialog(tailscaleAddress: String?, port: Int, onDismiss: () -> Unit) {
    val l10nPairADevice = stringResource(Res.string.platform_pair_a_device)
    val l10nCouldnTSavePairing = stringResource(Res.string.platform_couldn_t_save_pairing_file)
    val l10nPreparing = stringResource(Res.string.platform_preparing)
    val l10nCopyInvitation = stringResource(Res.string.platform_copy_invitation)
    val l10nOnTheOtherDevice = stringResource(Res.string.platform_on_the_other_device_choose_add)
    val l10nComputerAddress = stringResource(Res.string.platform_computer_address)
    val l10nAnyoneWithThisInvitation = stringResource(Res.string.platform_anyone_with_this_invitation_can_connect)
    val l10nSaveAsFile = stringResource(Res.string.platform_save_as_file)
    val l10nInvitationCopied = stringResource(Res.string.platform_invitation_copied)
    var address by remember { mutableStateOf(tailscaleAddress?.let { pairingEndpoint(it, port) }.orEmpty()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var saved by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        if (address.isBlank()) {
            val local = withContext(Dispatchers.IO) {
                suspendRunCatching {
                    NetworkInterface.getNetworkInterfaces().toList()
                        .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                        .flatMap { it.inetAddresses.toList() }
                        .filterIsInstance<Inet4Address>()
                        .firstOrNull { it.isSiteLocalAddress && !it.isLinkLocalAddress }?.hostAddress
                }.getOrNull()
            }
            if (address.isBlank() && local != null) address = pairingEndpoint(local, port)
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
                        try {
                            val payload = withContext(Dispatchers.IO) {
                                val directory = Files.createTempDirectory("lumina-pairing-").toFile()
                                val output = File(directory, "pairing.json")
                                try {
                                    DesktopHostLauncher.current.exportPairing(address.trim(), output)
                                    output.readText()
                                } finally {
                                    output.delete()
                                    directory.delete()
                                }
                            }
                            writeClipboardText(payload)
                            saved = true
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            error = failure.message ?: l10nCouldnTSavePairing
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
            address = it
            saved = false
        }, l10nComputerAddress, enabled = !busy)
        com.lumina.ui.components.LuminaDialogText(l10nAnyoneWithThisInvitation)
        OmarchyTextButton(onClick = {
            scope.launch {
                busy = true
                error = null
                try {
                    choosePairingFile()?.let { DesktopHostLauncher.current.exportPairing(address.trim(), it) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.message ?: l10nCouldnTSavePairing
                } finally {
                    busy = false
                }
            }
        }, enabled = !busy && address.isNotBlank()) { Text(l10nSaveAsFile) }
        if (saved) Text(l10nInvitationCopied, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

private suspend fun choosePairingFile(): File? {
    val title = getString(Res.string.pio_save_pairing_file)
    return showPairingFileDialog(title)
}

private suspend fun showPairingFileDialog(title: String): File? = suspendCancellableCoroutine { continuation ->
    EventQueue.invokeLater {
        if (!continuation.isActive) return@invokeLater
        val dialog = FileDialog(null as Frame?, title, FileDialog.SAVE)
        try {
            dialog.file = "lumina-pairing.json"
            dialog.isVisible = true
            val selected = dialog.file?.let { File(dialog.directory, it) }
            if (continuation.isActive) continuation.resume(selected)
        } finally {
            dialog.dispose()
        }
    }
}

private fun pairingEndpoint(host: String, port: Int): String =
    if (host.contains(':')) "[${host.removePrefix("[").removeSuffix("]") }]:$port" else "$host:$port"
