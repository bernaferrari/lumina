package com.lumina.ui.platform

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lumina.ui.components.ConnectionFormField
import com.lumina.ui.components.LuminaConnectionDialog
import com.lumina.ui.components.OmarchyButton
import com.lumina.ui.components.OmarchyTextButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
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
    var address by remember { mutableStateOf(tailscaleAddress?.let { pairingEndpoint(it, port) }.orEmpty()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var saved by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        if (address.isBlank()) {
            val local = withContext(Dispatchers.IO) {
                runCatching {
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
        title = "Pair a device",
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
                            error = failure.message ?: "Couldn’t save pairing file."
                        } finally {
                            busy = false
                        }
                    }
                },
                enabled = !busy && address.isNotBlank(),
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text(if (busy) "Preparing…" else "Copy invitation") }
        },
    ) {
        com.lumina.ui.components.LuminaDialogText(
            "On the other device, choose Add computer → Address or invitation, then paste the invitation.",
        )
        ConnectionFormField(address, {
            address = it
            saved = false
        }, "Computer address", enabled = !busy)
        com.lumina.ui.components.LuminaDialogText("Anyone with this invitation can connect. Send it privately.")
        OmarchyTextButton(onClick = {
            scope.launch {
                busy = true
                error = null
                try {
                    choosePairingFile()?.let { DesktopHostLauncher.current.exportPairing(address.trim(), it) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.message ?: "Couldn’t save pairing file."
                } finally {
                    busy = false
                }
            }
        }, enabled = !busy && address.isNotBlank()) { Text("Save as file…") }
        if (saved) Text("Invitation copied", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

private suspend fun choosePairingFile(): File? = suspendCancellableCoroutine { continuation ->
    EventQueue.invokeLater {
        if (!continuation.isActive) return@invokeLater
        val dialog = FileDialog(null as Frame?, "Save pairing file", FileDialog.SAVE)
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
