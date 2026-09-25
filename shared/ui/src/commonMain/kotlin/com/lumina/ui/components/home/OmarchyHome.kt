package com.lumina.ui.components.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.connectivity.rdp.isRdpHostId
import com.lumina.connectivity.vnc.isVncHostId
import com.lumina.domain.model.ConnectivityPath
import com.lumina.domain.model.DiscoverySighting
import com.lumina.domain.model.HostOnlineStatus
import com.lumina.domain.model.RemoteHost
import com.lumina.domain.model.TransportPreference
import com.lumina.domain.model.userLabel
import com.lumina.ui.components.OmarchyButton
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.res.*
import com.lumina.ui.viewmodel.friendlyPlatformLabel
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

internal val HomeGroupShape = RoundedCornerShape(4.dp)

/**
 * ⌘K / Ctrl+K opens search from anywhere on the home screen. Clicking empty space or
 * non-focusable content (like the logo) restores focus, so the shortcut keeps working.
 */
internal fun Modifier.homeSearchShortcut(onSearch: (() -> Unit)?): Modifier = composed {
    if (onSearch == null) return@composed this
    val focus = remember { FocusRequester() }
    var hasFocus by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { focus.requestFocus() }
    focusRequester(focus).onFocusChanged { hasFocus = it.hasFocus }.pointerInput(focus) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Final)
                if (event.type == PointerEventType.Release && event.changes.none { it.isConsumed }) {
                    scope.launch {
                        // Wait a frame so a button click (or the platform clearing focus) settles first.
                        withFrameNanos { }
                        if (!hasFocus) focus.requestFocus()
                    }
                }
            }
        }
    }.onPreviewKeyEvent { event ->
        if (event.type == KeyEventType.KeyDown && event.key == Key.K && (event.isMetaPressed || event.isCtrlPressed)) {
            onSearch()
            true
        } else {
            false
        }
    }.focusable()
}

/**
 * One home on every size: a heading with the two things you do here (find, add),
 * then one list of computers. Tapping a computer connects; everything else is in its options.
 */
@Composable
internal fun OmarchyHome(
    hosts: List<RemoteHost>,
    error: String?,
    onAdd: () -> Unit,
    onConnect: (RemoteHost) -> Unit,
    onDismissError: () -> Unit,
    modifier: Modifier = Modifier,
    onSetup: () -> Unit = onAdd,
    onRename: (RemoteHost) -> Unit = {},
    onRemove: (RemoteHost) -> Unit = {},
    reachability: Map<String, HostOnlineStatus> = emptyMap(),
    otherComputers: @Composable (divider: @Composable () -> Unit) -> Unit = {},
    hasOtherComputers: Boolean = false,
    footer: LazyListScope.() -> Unit = {},
    onSearch: (() -> Unit)? = null,
    onOpenCompanion: ((RemoteHost) -> Unit)? = null,
    onSetTransport: ((RemoteHost, TransportPreference) -> Unit)? = null,
    transportOverrides: Map<String, TransportPreference> = emptyMap(),
    defaultTransport: TransportPreference = TransportPreference.AUTO,
    desktopLayout: Boolean = false,
) {
    val isEmpty = hosts.isEmpty() && !hasOtherComputers
    val gutter = if (desktopLayout) 40.dp else 16.dp
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = gutter,
            end = gutter,
            top = if (desktopLayout) 48.dp else 20.dp,
            bottom = if (desktopLayout) 40.dp else 32.dp,
        ),
        verticalArrangement = if (isEmpty && error == null) Arrangement.Center else Arrangement.Top,
        horizontalAlignment = if (isEmpty) Alignment.CenterHorizontally else Alignment.Start,
    ) {
        if (error != null) {
            item(key = "error") {
                ConnectionIssue(
                    error,
                    onDismissError,
                    Modifier.padding(bottom = 20.dp).then(if (isEmpty) Modifier.widthIn(max = 420.dp) else Modifier),
                )
            }
        }
        if (isEmpty) {
            item(key = "empty") { EmptyHome(onAdd = onAdd, onSetup = onSetup) }
            return@LazyColumn
        }
        item(key = "heading") {
            Row(
                Modifier.fillMaxWidth().padding(bottom = if (desktopLayout) 20.dp else 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(Res.string.ux_computers),
                    style = MaterialTheme.typography.headlineLarge.copy(
                        fontSize = if (desktopLayout) 32.sp else 26.sp,
                        lineHeight = if (desktopLayout) 38.sp else 32.sp,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = if (desktopLayout) (-0.9).sp else (-0.6).sp,
                    ),
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f),
                )
                if (onSearch != null) {
                    IconButton(onClick = onSearch, modifier = Modifier.size(44.dp)) {
                        Icon(
                            OmarchyHomeIcons.Search,
                            contentDescription = stringResource(Res.string.home_search_computers),
                            modifier = Modifier.size(19.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                }
                AddComputerButton(onAdd, label = stringResource(if (desktopLayout) Res.string.ux_add_computer else Res.string.ux_add))
            }
        }
        item(key = "computers") {
            Column(
                Modifier.fillMaxWidth()
                    .clip(HomeGroupShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.5f))
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f), HomeGroupShape),
            ) {
                val divider: @Composable () -> Unit = {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                }
                hosts.forEachIndexed { index, host ->
                    if (index > 0) divider()
                    LuminaHostRow(
                        host = host,
                        status = reachability[host.id],
                        desktopLayout = desktopLayout,
                        onConnect = { onConnect(host) },
                        onRename = { onRename(host) },
                        onRemove = { onRemove(host) },
                        onOpenCompanion = onOpenCompanion?.let { open -> { open(host) } },
                        transport = transportOverrides[host.id] ?: defaultTransport,
                        onSetTransport = onSetTransport
                            ?.takeUnless { isVncHostId(host.id) || isRdpHostId(host.id) }
                            ?.let { set -> { preference: TransportPreference -> set(host, preference) } },
                    )
                }
                if (hosts.isNotEmpty() && hasOtherComputers) divider()
                otherComputers(divider)
            }
        }
        footer()
    }
}

@Composable
private fun LuminaHostRow(
    host: RemoteHost,
    status: HostOnlineStatus?,
    desktopLayout: Boolean,
    onConnect: () -> Unit,
    onRename: () -> Unit,
    onRemove: () -> Unit,
    onOpenCompanion: (() -> Unit)?,
    transport: TransportPreference,
    onSetTransport: ((TransportPreference) -> Unit)?,
) {
    val nearby = host.presence.discoverySighting == DiscoverySighting.MDNS
    val available = nearby || host.online || status?.online == true
    val lastSeen = status?.lastSeenEpochMs.takeUnless { available }
    val where = when {
        lastSeen != null -> stringResource(Res.string.home_status_last_seen, localizedLastSeenLabel(lastSeen))
        else -> homeConnectionPathLabel(host)
    }
    ComputerConnectionRow(
        title = host.displayName,
        subtitle = "${friendlyPlatformLabel(host.platform)} · $where",
        tone = if (available) ComputerRowTone.Ready else ComputerRowTone.Quiet,
        desktopLayout = desktopLayout,
        onConnect = onConnect,
        onEdit = onRename,
        onRemove = onRemove,
        editLabel = stringResource(Res.string.ux_rename),
        extraActions = { dismiss ->
            var choosingRoute by remember { mutableStateOf(false) }
            if (onOpenCompanion != null) {
                ComputerMenuItem(stringResource(Res.string.ux_open_remote_controls), OmarchyHomeIcons.Remote) {
                    dismiss()
                    onOpenCompanion()
                }
            }
            if (onSetTransport != null) {
                ComputerMenuItem(
                    stringResource(Res.string.ux_connection_method),
                    OmarchyHomeIcons.Route,
                    trailing = transport.userLabel(),
                ) { choosingRoute = !choosingRoute }
                if (choosingRoute) {
                    HostTransportMenuItems(selected = transport) { preference ->
                        dismiss()
                        onSetTransport(preference)
                    }
                }
            }
        },
    )
}

@Composable
private fun AddComputerButton(onAdd: () -> Unit, label: String) {
    OmarchyButton(
        onClick = onAdd,
        shape = HomeGroupShape,
        modifier = Modifier.heightIn(min = 44.dp),
        contentPadding = PaddingValues(start = 14.dp, end = 16.dp, top = 10.dp, bottom = 10.dp),
    ) {
        Icon(OmarchyHomeIcons.Add, null, Modifier.size(17.dp))
        Spacer(Modifier.width(8.dp))
        Text(label, style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.sp))
    }
}

/** First run: one clear action, and a way forward when the other computer isn't ready yet. */
@Composable
private fun EmptyHome(onAdd: () -> Unit, onSetup: () -> Unit) {
    Column(
        Modifier.widthIn(max = 420.dp).fillMaxWidth().padding(vertical = 40.dp, horizontal = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(64.dp)
                .clip(HomeGroupShape)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.3f))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, HomeGroupShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(OmarchyHomeIcons.Computer, null, Modifier.size(28.dp), tint = MaterialTheme.colorScheme.primary)
        }
        Spacer(Modifier.height(24.dp))
        Text(
            stringResource(Res.string.ux_home_empty_title),
            style = MaterialTheme.typography.headlineMedium.copy(fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight.Medium, letterSpacing = (-0.6).sp),
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(Res.string.ux_home_empty_subtitle),
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, letterSpacing = 0.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(28.dp))
        AddComputerButton(onAdd, label = stringResource(Res.string.ux_add_computer))
        Spacer(Modifier.height(6.dp))
        OmarchyTextButton(onClick = onSetup, modifier = Modifier.heightIn(min = 44.dp)) {
            Text(stringResource(Res.string.ux_setup_other_computer), style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, letterSpacing = 0.sp))
        }
    }
}

/** A quiet notice: neutral surface, a thin error accent, one line, and details on demand. */
@Composable
private fun ConnectionIssue(error: String, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    var details by remember(error) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Row(
        modifier.fillMaxWidth()
            .clip(HomeGroupShape)
            .background(colors.surfaceContainerLow.copy(alpha = 0.7f))
            .border(1.dp, colors.outlineVariant.copy(alpha = 0.7f), HomeGroupShape)
            .height(IntrinsicSize.Min),
    ) {
        Box(Modifier.width(2.dp).fillMaxHeight().background(colors.error))
        Row(
            Modifier.weight(1f).padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(OmarchyHomeIcons.Warning, null, Modifier.size(16.dp), tint = colors.error)
            Column(Modifier.weight(1f).padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    stringResource(Res.string.ux_connection_issue),
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.sp),
                )
                Text(
                    if (details) error else stringResource(Res.string.ux_connection_help),
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontSize = 12.sp,
                        letterSpacing = 0.sp,
                        fontFamily = if (details) androidx.compose.ui.text.font.FontFamily.Monospace else null,
                    ),
                    color = colors.onSurfaceVariant,
                )
            }
            Text(
                stringResource(if (details) Res.string.ux_hide_details else Res.string.ux_details_short),
                Modifier.clip(HomeGroupShape).clickable(role = androidx.compose.ui.semantics.Role.Button) { details = !details }
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp, letterSpacing = 0.sp),
                color = colors.primary,
            )
            IconButton(onClick = onDismiss, modifier = Modifier.size(36.dp)) {
                Icon(OmarchyHomeIcons.Close, stringResource(Res.string.dismiss), Modifier.size(14.dp), tint = colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun homeConnectionPathLabel(host: RemoteHost): String = stringResource(
    when {
        host.presence.discoverySighting == DiscoverySighting.MDNS -> Res.string.ux_path_nearby
        host.path == ConnectivityPath.TAILSCALE -> Res.string.ux_path_tailscale
        host.path == ConnectivityPath.WIREGUARD -> Res.string.ux_path_private
        host.path == ConnectivityPath.RELAY -> Res.string.ux_path_internet
        host.path == ConnectivityPath.DIRECT_P2P -> Res.string.ux_path_direct
        else -> Res.string.ux_path_saved
    },
)
