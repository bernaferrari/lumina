package com.luminaflex.ui.platform

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import com.luminaflex.ui.components.ConnectionFormField
import com.luminaflex.ui.components.LuminaConnectionDialog
import com.luminaflex.ui.components.OmarchyButton
import java.awt.EventQueue
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

@Composable
internal fun DesktopPairingDialog(tailscaleAddress: String?, onDismiss: () -> Unit) {
    var address by remember { mutableStateOf(tailscaleAddress?.let { "$it:4433" }.orEmpty()) }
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
            if (address.isBlank() && local != null) address = "$local:4433"
        }
    }
    LuminaConnectionDialog(
        title = "Pair a device", onDismiss = onDismiss, busy = busy,
        footer = {
            OmarchyButton(
                onClick = {
                    scope.launch {
                        busy = true
                        error = null
                        try {
                            val file = choosePairingFile()
                            if (file != null) {
                                DesktopHostLauncher.exportPairing(address.trim(), file)
                                saved = true
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            error = failure.message ?: "Couldn’t save pairing file."
                        } finally {
                            busy = false
                        }
                    }
                }, enabled = !busy && address.isNotBlank(), modifier = Modifier.fillMaxWidth(),
            ) { Text(if (busy) "Saving…" else "Save pairing file") }
        },
    ) {
        Text("Open this file in LuminaFlex on the device you want to connect.", style = MaterialTheme.typography.bodyMedium)
        ConnectionFormField(address, { address = it; saved = false }, "Computer address", enabled = !busy)
        Text("The file grants access to this computer. Send it privately.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (saved) Text("Pairing file saved", color = MaterialTheme.colorScheme.primary)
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
