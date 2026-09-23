package com.luminaflex.ui.components.home

import androidx.compose.foundation.focusable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.luminaflex.connectivity.vnc.isVncHostId
import com.luminaflex.connectivity.rdp.isRdpHostId
import com.luminaflex.domain.model.DiscoverySighting
import com.luminaflex.domain.model.RemoteHost
import com.luminaflex.domain.model.TransportPreference
import com.luminaflex.ui.components.OmarchyButton
import com.luminaflex.ui.components.OmarchyTextButton
import com.luminaflex.ui.platform.supportsMdnsDiscovery
import com.luminaflex.ui.res.*
import com.luminaflex.ui.viewmodel.friendlyPlatformLabel
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import org.jetbrains.compose.resources.stringResource

/** One home on every platform: compact computer rows and contextual connection actions. */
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
    desktopOtherComputers: @Composable () -> Unit = {},
    hasOtherComputers: Boolean = false,
    onShare: (() -> Unit)? = null,
    onSearch: (() -> Unit)? = null,
    onOpenCompanion: ((RemoteHost) -> Unit)? = null,
    onSetTransport: ((RemoteHost, TransportPreference) -> Unit)? = null,
    transportOverrides: Map<String, TransportPreference> = emptyMap(),
    defaultTransport: TransportPreference = TransportPreference.AUTO,
    desktopLayout: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val isEmpty = hosts.isEmpty() && !hasOtherComputers
    val focus = remember { FocusRequester() }
    var homeHasFocus by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { if (onSearch != null) focus.requestFocus() }
    LazyColumn(
        modifier = modifier.fillMaxSize().focusRequester(focus).onFocusChanged { homeHasFocus = it.hasFocus }.pointerInput(focus) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Final)
                    if (event.type == PointerEventType.Release && onSearch != null && event.changes.none { it.isConsumed }) {
                        scope.launch {
                            // Restore shortcuts after a blank-area click, without stealing focus from consumed button clicks.
                            yield()
                            if (!homeHasFocus) focus.requestFocus()
                        }
                    }
                }
            }
        }.onPreviewKeyEvent { event ->
            if (event.type == KeyEventType.KeyDown &&
                event.key == Key.K &&
                (event.isMetaPressed || event.isCtrlPressed) &&
                onSearch != null
            ) {
                onSearch()
                true
            } else {
                false
            }
        }.focusable(),
        contentPadding = PaddingValues(
            start = if (desktopLayout) 40.dp else 20.dp,
            end = if (desktopLayout) 40.dp else 20.dp,
            top = if (desktopLayout) 55.dp else 16.dp,
            bottom = if (desktopLayout) 34.dp else 32.dp,
        ),
        verticalArrangement = if (isEmpty && error == null) Arrangement.Center else Arrangement.Top,
        horizontalAlignment = if (isEmpty) androidx.compose.ui.Alignment.CenterHorizontally else androidx.compose.ui.Alignment.Start,
    ) {
        if (!desktopLayout) {
            item {
                OmarchyEditorialHero(
                    computerCount = hosts.size + if (hasOtherComputers) 1 else 0,
                    showPrimaryAction = hosts.isEmpty() && !hasOtherComputers && !desktopLayout,
                    onPrimaryAction = onAdd,
                    modifier = if (isEmpty) Modifier.widthIn(max = 420.dp) else Modifier,
                )
            }
        } else if (isEmpty) {
            item { DesktopEmptyHome(onAdd = onAdd) }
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
                        OmarchyTextButton(onClick = onAdd) { Text(stringResource(Res.string.ux_add_computer)) }
                        OmarchyTextButton(onClick = onDismissError) { Text(stringResource(Res.string.cancel)) }
                    }
                    OmarchyTextButton(onClick = { details = !details }) { Text(stringResource(Res.string.ux_details)) }
                    if (details) Text(error, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        if (hosts.isNotEmpty() || hasOtherComputers) {
            item {
                Row(
                    Modifier.fillMaxWidth().padding(top = if (desktopLayout) 0.dp else 12.dp, bottom = if (desktopLayout) 24.dp else 8.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(Res.string.ux_computers),
                        style = if (desktopLayout) MaterialTheme.typography.headlineLarge.copy(
                            fontSize = 32.sp,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
                            letterSpacing = (-0.9).sp,
                        ) else MaterialTheme.typography.labelMedium,
                        color = if (desktopLayout) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f),
                    )
                    if (desktopLayout && onSearch != null) {
                        IconButton(onClick = onSearch, modifier = Modifier.size(44.dp)) {
                            Icon(OmarchyHomeIcons.Search, contentDescription = "Find a computer", modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (desktopLayout) {
                        OmarchyButton(
                            onClick = onAdd,
                            shape = RoundedCornerShape(4.dp),
                            modifier = Modifier.heightIn(min = 44.dp),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                        ) {
                            Icon(OmarchyHomeIcons.Add, null, Modifier.size(17.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(
                                stringResource(Res.string.ux_add_computer),
                                style = MaterialTheme.typography.labelLarge.copy(
                                    fontSize = 13.sp,
                                    fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
                                    letterSpacing = 0.sp,
                                ),
                            )
                        }
                    } else {
                        OmarchyTextButton(onClick = onAdd, modifier = Modifier.heightIn(min = 48.dp)) {
                            Icon(OmarchyHomeIcons.Add, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(Res.string.ux_add_computer))
                        }
                    }
                }
            }
        }
        if (desktopLayout && (hosts.isNotEmpty() || hasOtherComputers)) {
            item(key = "computer-group") {
                Column(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(4.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.42f))
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.72f), RoundedCornerShape(4.dp)),
                ) {
                    hosts.forEachIndexed { index, host ->
                        if (index > 0) androidx.compose.material3.HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.58f),
                        )
                        ComputerConnectionRow(
                            title = host.displayName,
                            subtitle = "${friendlyPlatformLabel(host.platform)} · ${homeConnectionPathLabel(host)}",
                            status = when {
                                host.presence.discoverySighting == DiscoverySighting.MDNS -> null
                                host.online || reachability[host.id]?.online == true -> Res.string.ux_available
                                reachability[host.id]?.lastSeenEpochMs != null -> Res.string.ux_offline
                                else -> null
                            }?.let { stringResource(it) },
                            desktopLayout = true,
                            groupedDesktopRow = true,
                            onConnect = { onConnect(host) },
                            onEdit = { onRename(host) },
                            onRemove = { onRemove(host) },
                            editLabel = "Rename",
                            extraActions = { dismiss ->
                                if (onOpenCompanion != null) {
                                    DropdownMenuItem(text = { Text("Open remote controls") }, onClick = {
                                        dismiss()
                                        onOpenCompanion(host)
                                    })
                                }
                                if (!isVncHostId(host.id) && !isRdpHostId(host.id)) {
                                    onSetTransport?.let { setTransport ->
                                        HostTransportMenuItems(
                                            selected = transportOverrides[host.id] ?: defaultTransport,
                                            onSelect = { preference ->
                                                dismiss()
                                                setTransport(host, preference)
                                            },
                                        )
                                    }
                                }
                            },
                        )
                    }
                    if (hosts.isNotEmpty() && hasOtherComputers) androidx.compose.material3.HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.58f),
                    )
                    desktopOtherComputers()
                }
            }
        } else {
            itemsIndexed(hosts, key = { _, host -> host.id }) { _, host ->
                ComputerConnectionRow(
                    title = host.displayName,
                    subtitle = "${friendlyPlatformLabel(host.platform)} · ${homeConnectionPathLabel(host)}",
                    status = when {
                        host.presence.discoverySighting == DiscoverySighting.MDNS -> null
                        host.online || reachability[host.id]?.online == true -> Res.string.ux_available
                        reachability[host.id]?.lastSeenEpochMs != null -> Res.string.ux_offline
                        else -> null
                    }?.let { stringResource(it) },
                    desktopLayout = desktopLayout,
                    onConnect = { onConnect(host) },
                    onEdit = { onRename(host) },
                    onRemove = { onRemove(host) },
                    editLabel = "Rename",
                )
            }
        }
        // Protocol entries use these same compact rows, before utility actions.
        otherComputers()
        item {
            FlowRow(
                Modifier.fillMaxWidth().padding(top = 16.dp),
                horizontalArrangement = if (isEmpty) Arrangement.spacedBy(8.dp, androidx.compose.ui.Alignment.CenterHorizontally) else Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(0.dp),
            ) {
                if (supportsMdnsDiscovery) {
                    OmarchyTextButton(onClick = onDiscover, modifier = Modifier.heightIn(min = 48.dp)) {
                        if (discovering) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(OmarchyHomeIcons.Nearby, null, Modifier.size(18.dp))
                        }
                        Spacer(Modifier.width(8.dp))
                        Text(
                            stringResource(if (discovering) Res.string.ux_searching else Res.string.ux_nearby),
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
                                letterSpacing = 0.sp,
                            ),
                        )
                    }
                }
                if (onShare != null && !desktopLayout) {
                    OmarchyTextButton(onClick = onShare, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(Res.string.home_share_this_computer))
                    }
                }
            }
        }
    }
}

@Composable
private fun DesktopEmptyHome(onAdd: () -> Unit) {
    Column(
        Modifier.widthIn(max = 510.dp).fillMaxWidth().padding(vertical = 56.dp, horizontal = 16.dp),
        horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(60.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.3f))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(5.dp)),
            contentAlignment = androidx.compose.ui.Alignment.Center,
        ) {
            Icon(OmarchyHomeIcons.Computer, null, Modifier.size(28.dp), tint = MaterialTheme.colorScheme.primary)
        }
        Spacer(Modifier.height(24.dp))
        Text(
            stringResource(Res.string.ux_home_empty_title),
            style = MaterialTheme.typography.headlineMedium.copy(
                fontSize = 26.sp,
                fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
                letterSpacing = (-0.6).sp,
            ),
        )
        Spacer(Modifier.height(12.dp))
        Text(stringResource(Res.string.ux_home_empty_subtitle), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(23.dp))
        OmarchyButton(onClick = onAdd, shape = RoundedCornerShape(4.dp), modifier = Modifier.heightIn(min = 44.dp)) {
            Icon(OmarchyHomeIcons.Add, null, Modifier.size(17.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(Res.string.ux_add_computer))
        }
    }
}

private fun homeConnectionPathLabel(host: RemoteHost): String = when {
    host.presence.discoverySighting == DiscoverySighting.MDNS -> "On this network"
    host.path == com.luminaflex.domain.model.ConnectivityPath.TAILSCALE -> "Tailscale"
    host.path == com.luminaflex.domain.model.ConnectivityPath.WIREGUARD -> "Private network"
    host.path == com.luminaflex.domain.model.ConnectivityPath.RELAY -> "Internet"
    host.path == com.luminaflex.domain.model.ConnectivityPath.DIRECT_P2P -> "Direct"
    else -> "Saved address"
}

/** Editorial landing block shared by the saved-host and first-run home states. */
@Composable
internal fun OmarchyEditorialHero(
    computerCount: Int,
    showPrimaryAction: Boolean,
    onPrimaryAction: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val motion = rememberHeroPixelMotion()
    val empty = computerCount == 0
    Column(modifier.fillMaxWidth(), horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
        Box(Modifier.fillMaxWidth().clip(RectangleShape).heroPixelMotion(motion)) {
            OmarchyPixelField(Modifier.matchParentSize(), motion)
            LuminaPixelWordmark(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = if (empty) 24.dp else 16.dp)
                    .height(if (empty) 58.dp else 36.dp),
                motion,
            )
        }
        if (showPrimaryAction) {
            Spacer(Modifier.height(12.dp))
            OmarchyButton(
                onClick = onPrimaryAction,
                shape = RectangleShape,
                modifier = Modifier.heightIn(min = 48.dp),
                contentPadding = PaddingValues(horizontal = 24.dp, vertical = 12.dp),
            ) {
                Icon(OmarchyHomeIcons.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(Res.string.ux_add_computer))
            }
        }
    }
}
