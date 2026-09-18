package com.luminaflex.ui.components.home

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.text.style.TextOverflow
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
    otherComputers: LazyListScope.() -> Unit = {},
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 112.dp),
        verticalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        item {
            OmarchyEditorialHero(
                computerCount = hosts.size,
                showPrimaryAction = hosts.isEmpty(),
                onPrimaryAction = onAdd,
            )
        }
        if (error != null) {
            item {
                Column(
                    Modifier.fillMaxWidth().padding(vertical = 16.dp).border(1.dp, MaterialTheme.colorScheme.error).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Connection error", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
                    Text(error, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Check the host and network, then try again.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(onClick = onDismissError, modifier = Modifier.heightIn(min = 48.dp)) { Text("Dismiss") }
                }
            }
        }
        if (hosts.isNotEmpty()) {
            item {
                Row(
                    Modifier.fillMaxWidth().padding(top = 12.dp).computerPanelEdge(top = true).padding(start = 14.dp, end = 4.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                ) {
                    Text(
                        "Computers",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onAdd, modifier = Modifier.heightIn(min = 48.dp)) {
                        Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Add")
                    }
                }
            }
        }
        itemsIndexed(hosts, key = { _, host -> host.id }) { index, host ->
            Column(Modifier.fillMaxWidth().computerPanelEdge(bottom = index == hosts.lastIndex)) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 72.dp).clickable {
                        onConnect(host)
                    }.padding(start = 14.dp, end = 4.dp, top = 12.dp, bottom = 12.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(Icons.Rounded.Computer, null, Modifier.size(22.dp).padding(1.dp), tint = MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(host.displayName, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(
                            if (host.online) "Online" else "Saved",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (host.online) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    var optionsVisible by remember { mutableStateOf(false) }
                    Box {
                        IconButton(onClick = { optionsVisible = true }, modifier = Modifier.size(48.dp)) {
                            Icon(Icons.Rounded.MoreVert, "Options for ${host.displayName}")
                        }
                        DropdownMenu(expanded = optionsVisible, onDismissRequest = { optionsVisible = false }) {
                            DropdownMenuItem(text = { Text("Rename") }, onClick = {
                                optionsVisible = false
                                onRename(host)
                            })
                            DropdownMenuItem(text = { Text("Remove computer") }, onClick = {
                                optionsVisible = false
                                onRemove(host)
                            })
                        }
                    }
                }
                if (index < hosts.lastIndex) {
                    HorizontalDivider(
                        modifier = Modifier.padding(start = 48.dp, end = 14.dp),
                        thickness = 0.5.dp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f),
                    )
                }
            }
        }
        item {
            OutlinedButton(
                onClick = onDiscover,
                enabled = !discovering,
                modifier = Modifier.fillMaxWidth().padding(top = 16.dp).heightIn(min = 48.dp),
                shape = RectangleShape,
            ) {
                if (discovering) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                } else {
                    Icon(Icons.Rounded.Radar, null)
                }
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

/** Continuous edges across lazy rows keep the group framed without eager composition. */
@Composable
private fun Modifier.computerPanelEdge(top: Boolean = false, bottom: Boolean = false): Modifier {
    val edge = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f)
    return drawBehind {
        val stroke = 1.dp.toPx()
        val inset = stroke / 2
        drawLine(edge, Offset(inset, 0f), Offset(inset, size.height), stroke)
        drawLine(edge, Offset(size.width - inset, 0f), Offset(size.width - inset, size.height), stroke)
        if (top) drawLine(edge, Offset(0f, inset), Offset(size.width, inset), stroke)
        if (bottom) drawLine(edge, Offset(0f, size.height - inset), Offset(size.width, size.height - inset), stroke)
    }
}

/** Editorial landing block shared by the saved-host and first-run home states. */
@Composable
internal fun OmarchyEditorialHero(
    computerCount: Int,
    showPrimaryAction: Boolean,
    onPrimaryAction: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier.fillMaxWidth().clip(RectangleShape)) {
        OmarchyPixelField(Modifier.matchParentSize())
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = if (computerCount == 0) 24.dp else 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            LuminaPixelWordmark(Modifier.fillMaxWidth().height(58.dp))
            if (computerCount == 0) {
                Text(
                    "Control your computer’s windows, workspaces, and apps.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (showPrimaryAction) {
                Button(
                    onClick = onPrimaryAction,
                    shape = RectangleShape,
                    modifier = Modifier.heightIn(min = 48.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (computerCount == 0) "Add computer" else "Add another")
                }
            }
        }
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
    ModalBottomSheet(onDismissRequest = {
        if (!busy) onDismiss()
    }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(if (preview == null) "Add computer" else "Confirm computer", style = MaterialTheme.typography.headlineMedium)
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
                        Text(preview.certificateFingerprint.chunked(4).joinToString(" "), style = MaterialTheme.typography.bodySmall)
                    }
                }
                Button(onClick = onConfirm, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                    Text(if (busy) "Adding computer…" else "Add & open controls")
                }
            } else {
                Text(
                    "Set up the host once, then open its pairing link on your phone. Already have a link? Paste it below.",
                    style = MaterialTheme.typography.bodyLarge,
                )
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
                    OutlinedButton(onClick = {
                        readClipboardText()?.let { link = it }
                    }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Paste") }
                    Button(onClick = {
                        onPreview(link)
                    }, enabled = link.isNotBlank(), modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Review computer") }
                }
                TextButton(onClick = { instructions = !instructions }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (instructions) "Hide host setup" else "Set up the host first")
                }
                if (instructions) {
                    Text("On your Omarchy computer", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "From a LuminaFlex source checkout, run the setup script with your LAN or Tailscale address. " +
                            "This development build needs Rust and the host’s build dependencies installed.",
                    )
                    Text(
                        "./scripts/setup-omarchy.sh --address=YOUR_HOST:4433 --pairing=\"\$HOME/lumina-pairing.txt\"",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        "Transfer the pairing file privately to your phone, then copy its link here. Keep both devices on the same " +
                            "network, or sign into Tailscale on both for access away from home.",
                    )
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
