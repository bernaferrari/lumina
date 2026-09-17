package com.luminaflex.ui.components.home

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.luminaflex.connectivity.pairing.PairingPreview
import com.luminaflex.domain.model.RemoteHost
import com.luminaflex.ui.platform.readClipboardText

/** Mobile home keeps connection choices out of the everyday control flow. */
@Composable
internal fun OmarchyHome(
    hosts: List<RemoteHost>,
    discovering: Boolean,
    error: String?,
    onAdd: () -> Unit,
    onDiscover: () -> Unit,
    onConnect: (RemoteHost) -> Unit,
    onDismissError: () -> Unit,
    onRename: (RemoteHost) -> Unit = {},
    onRemove: (RemoteHost) -> Unit = {},
    showIntroduction: Boolean = hosts.isEmpty(),
    otherComputers: LazyListScope.() -> Unit = {},
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 112.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (showIntroduction) item {
            Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.primaryContainer) {
                Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Icon(Icons.Rounded.TouchApp, null, Modifier.size(40.dp))
                    Text("Your desktop.\nWithin reach.", style = MaterialTheme.typography.headlineLarge)
                    Text("Switch workspaces, find a window, or change the mood. Your Omarchy controls, made for your thumbs.", style = MaterialTheme.typography.bodyLarge)
                    Button(onClick = onAdd, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                        Text("Set up Omarchy")
                    }
                    Text("Desktop controls work without a video stream. Sunshine screen sharing is still in development.", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        if (error != null) item {
            Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.errorContainer) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Couldn’t connect", style = MaterialTheme.typography.titleMedium)
                    Text(error, style = MaterialTheme.typography.bodyMedium)
                    Text("Check that the host is running and both devices are on the same network or connected to Tailscale.", style = MaterialTheme.typography.bodyMedium)
                    TextButton(onClick = onDismissError) { Text("Dismiss") }
                }
            }
        }
        if (hosts.isNotEmpty()) item { Text("Computers", style = MaterialTheme.typography.titleLarge) }
        items(hosts, key = { it.id }) { host ->
            ElevatedCard(onClick = { onConnect(host) }, modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(Icons.Rounded.Computer, null, Modifier.size(28.dp), tint = MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(host.displayName, style = MaterialTheme.typography.titleMedium)
                        Text(if (host.id.startsWith("cert_")) "Open desktop controls" else "Connect to computer", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    var optionsVisible by remember { mutableStateOf(false) }
                    Box {
                        IconButton(onClick = { optionsVisible = true }) {
                            Icon(Icons.Rounded.MoreVert, "Options for ${host.displayName}")
                        }
                        DropdownMenu(expanded = optionsVisible, onDismissRequest = { optionsVisible = false }) {
                            DropdownMenuItem(text = { Text("Rename") }, onClick = { optionsVisible = false; onRename(host) })
                            DropdownMenuItem(text = { Text("Remove computer") }, onClick = { optionsVisible = false; onRemove(host) })
                        }
                    }
                }
            }
        }
        item {
            OutlinedButton(onClick = onDiscover, enabled = !discovering, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                if (discovering) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                else Icon(Icons.Rounded.Radar, null)
                Spacer(Modifier.width(8.dp))
                Text(if (discovering) "Looking nearby…" else "Find nearby computers")
            }
        }
        // Saved Omarchy hosts stay primary. VNC/RDP and manual connection
        // paths come after the host list so the first screen answers “what can
        // I control now?” before presenting setup alternatives.
        otherComputers()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OmarchySetupSheet(
    preview: PairingPreview?,
    error: String?,
    busy: Boolean,
    onPreview: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    onVnc: () -> Unit,
    onRdp: () -> Unit,
) {
    var link by remember { mutableStateOf("") }
    var instructions by remember { mutableStateOf(false) }
    ModalBottomSheet(onDismissRequest = { if (!busy) onDismiss() }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(if (preview == null) "Add your Omarchy" else "Meet your computer", style = MaterialTheme.typography.headlineMedium)
            if (preview != null) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(preview.name, style = MaterialTheme.typography.titleLarge)
                        Text(preview.address, style = MaterialTheme.typography.bodyMedium)
                        Text("Only add a computer when this link came directly from its host.", style = MaterialTheme.typography.bodySmall)
                        Text("Fingerprint", style = MaterialTheme.typography.labelLarge)
                        Text(preview.certificateFingerprint.chunked(4).joinToString(" "), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    }
                }
                Button(onClick = onConfirm, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                    Text(if (busy) "Adding computer…" else "Add & open controls")
                }
            } else {
                Text("Set up the host once, then open its pairing link on your phone. Already have a link? Paste it below.", style = MaterialTheme.typography.bodyLarge)
                OutlinedTextField(
                    value = link,
                    onValueChange = { link = it },
                    label = { Text("Pairing link") },
                    placeholder = { Text("lumina://host?data=…") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2,
                    maxLines = 3,
                    textStyle = MaterialTheme.typography.bodyLarge,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = { readClipboardText()?.let { link = it } }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Paste") }
                    Button(onClick = { onPreview(link) }, enabled = link.isNotBlank(), modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Review computer") }
                }
                TextButton(onClick = { instructions = !instructions }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (instructions) "Hide host setup" else "Set up the host first")
                }
                if (instructions) {
                    Text("On your Omarchy computer", style = MaterialTheme.typography.titleMedium)
                    Text("From a LuminaFlex source checkout, run the setup script with your LAN or Tailscale address. This development build needs Rust and the host’s build dependencies installed.")
                    Text("./scripts/setup-omarchy.sh --address=YOUR_HOST:4433 --pairing=\"\$HOME/lumina-pairing.txt\"", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
                    Text("Transfer the pairing file privately to your phone, then copy its link here. Keep both devices on the same network, or sign into Tailscale on both for access away from home.")
                }
                HorizontalDivider()
                Text("Other computers", style = MaterialTheme.typography.titleSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TextButton(onClick = onVnc, modifier = Modifier.heightIn(min = 48.dp)) { Text("VNC") }
                    TextButton(onClick = onRdp, modifier = Modifier.heightIn(min = 48.dp)) { Text("Windows · RDP") }
                }
            }
            if (error != null) Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
