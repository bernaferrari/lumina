package com.luminaflex.ui.components.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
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
import com.luminaflex.domain.model.RemoteHost
import com.luminaflex.ui.platform.supportsMdnsDiscovery
import com.luminaflex.ui.res.*
import org.jetbrains.compose.resources.stringResource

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
    reachability: Map<String, com.luminaflex.domain.model.HostOnlineStatus> = emptyMap(),
    otherComputers: LazyListScope.() -> Unit = {},
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 112.dp),
        verticalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        if (hosts.isEmpty()) {
            item {
                OmarchyEditorialHero(
                    computerCount = hosts.size,
                    showPrimaryAction = hosts.isEmpty(),
                    onPrimaryAction = onAdd,
                )
            }
        }
        if (error != null) {
            item {
                var details by remember { mutableStateOf(false) }
                Column(Modifier.fillMaxWidth().padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Rounded.ErrorOutline, null, tint = MaterialTheme.colorScheme.error)
                        Text(stringResource(Res.string.ux_connection_issue), style = MaterialTheme.typography.titleMedium)
                    }
                    Text(stringResource(Res.string.ux_connection_help), style = MaterialTheme.typography.bodyLarge)
                    Row {
                        TextButton(onClick = onAdd) { Text(stringResource(Res.string.ux_add_computer)) }
                        TextButton(onClick = onDismissError) { Text(stringResource(Res.string.cancel)) }
                    }
                    TextButton(onClick = { details = !details }) { Text(stringResource(Res.string.ux_details)) }
                    if (details) Text(error, style = MaterialTheme.typography.bodySmall)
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
                        stringResource(Res.string.ux_computers),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onAdd, modifier = Modifier.heightIn(min = 48.dp)) {
                        Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(Res.string.ux_add_computer))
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
                            stringResource(
                                when {
                                    host.online || reachability[host.id]?.online == true -> Res.string.ux_available
                                    reachability[host.id]?.lastSeenEpochMs != null -> Res.string.ux_offline
                                    else -> Res.string.ux_unknown
                                },
                            ),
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
        if (supportsMdnsDiscovery) {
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
                    Text(stringResource(if (discovering) Res.string.ux_searching else Res.string.ux_nearby))
                }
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
                    stringResource(Res.string.ux_home_empty_body),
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
                    Text(stringResource(Res.string.ux_add_computer))
                }
            }
        }
    }
}
