package com.luminaflex.ui.components.home

import androidx.compose.foundation.focusable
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.DiscoverySighting
import com.luminaflex.domain.model.RemoteHost
import com.luminaflex.domain.model.TransportPreference
import com.luminaflex.domain.model.userLabel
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
    hasOtherComputers: Boolean = false,
    onShare: (() -> Unit)? = null,
    onSearch: (() -> Unit)? = null,
    onOpenCompanion: ((RemoteHost) -> Unit)? = null,
    onSetTransport: ((RemoteHost, TransportPreference) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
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
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        item {
            OmarchyEditorialHero(
                computerCount = hosts.size + if (hasOtherComputers) 1 else 0,
                showPrimaryAction = hosts.isEmpty() && !hasOtherComputers,
                onPrimaryAction = onAdd,
            )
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
                    Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 8.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(Res.string.ux_computers),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f),
                    )
                    if (onSearch != null) {
                        IconButton(onClick = onSearch, modifier = Modifier.size(48.dp)) {
                            Icon(Icons.Rounded.Search, stringResource(Res.string.home_search_computers))
                        }
                    }
                    OmarchyTextButton(onClick = onAdd, modifier = Modifier.heightIn(min = 48.dp)) {
                        Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(Res.string.ux_add_computer))
                    }
                }
            }
        }
        itemsIndexed(hosts, key = { _, host -> host.id }) { _, host ->
            ComputerConnectionRow(
                title = host.displayName,
                subtitle = host.address?.takeIf { it.isNotBlank() } ?: friendlyPlatformLabel(host.platform),
                status = stringResource(
                    when {
                        host.online || reachability[host.id]?.online == true -> Res.string.ux_available
                        reachability[host.id]?.lastSeenEpochMs != null -> Res.string.ux_offline
                        host.presence.discoverySighting == DiscoverySighting.MDNS -> Res.string.home_nearby
                        else -> Res.string.ux_unknown
                    },
                ),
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
                    onSetTransport?.let { setTransport ->
                        TransportPreference.entries.forEach { preference ->
                            DropdownMenuItem(text = { Text("Transport: ${preference.userLabel()}") }, onClick = {
                                dismiss()
                                setTransport(host, preference)
                            })
                        }
                    }
                },
            )
        }
        // Protocol entries use these same compact rows, before utility actions.
        otherComputers()
        item {
            FlowRow(
                Modifier.fillMaxWidth().padding(top = 16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                if (supportsMdnsDiscovery) {
                    OmarchyTextButton(onClick = onDiscover, modifier = Modifier.heightIn(min = 48.dp)) {
                        if (discovering) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Rounded.Radar, null, Modifier.size(18.dp))
                        }
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(if (discovering) Res.string.ux_searching else Res.string.ux_nearby))
                    }
                }
                if (onShare != null) {
                    OmarchyTextButton(onClick = onShare, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(Res.string.home_share_this_computer))
                    }
                }
            }
        }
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
    val motion = rememberHeroPixelMotion()
    val verticalPadding = if (computerCount == 0) 24.dp else 16.dp
    Column(modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().clip(RectangleShape).heroPixelMotion(motion)) {
            OmarchyPixelField(Modifier.matchParentSize(), motion)
            LuminaPixelWordmark(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = verticalPadding)
                    .height(if (computerCount == 0) 58.dp else 36.dp),
                motion,
            )
        }
        if (computerCount == 0 || showPrimaryAction) {
            Column(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = verticalPadding),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                if (computerCount == 0) {
                    Text(
                        stringResource(Res.string.ux_home_empty_body),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (showPrimaryAction) {
                    OmarchyButton(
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
}
