package com.lumina.ui.components.home

import androidx.compose.animation.core.animateFloat
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
import com.lumina.ui.res.Res
import com.lumina.ui.res.home_value_pair
import com.lumina.ui.text.asString
import com.lumina.ui.viewmodel.friendlyPlatformLabel
import com.lumina.ui.viewmodel.isTailnetCandidate
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

internal val HomeGroupShape = RoundedCornerShape(4.dp)

/** Where a row sits in the one rounded computer group. */
internal enum class ComputerGroupRowPosition { ONLY, FIRST, MIDDLE, LAST }

internal fun computerGroupRowPosition(index: Int, count: Int): ComputerGroupRowPosition = when {
    count <= 1 -> ComputerGroupRowPosition.ONLY
    index == 0 -> ComputerGroupRowPosition.FIRST
    index == count - 1 -> ComputerGroupRowPosition.LAST
    else -> ComputerGroupRowPosition.MIDDLE
}

/**
 * One computer group is one rounded card, but every row is its own keyed lazy item, so
 * each row carries its slice of the card: the background, its stretch of the outline
 * (rounded only on the group's outer corners), and the divider below it. Keyed rows keep
 * scroll position and open menus attached to a computer as the list data changes.
 */
@Composable
internal fun Modifier.computerGroupRow(position: ComputerGroupRowPosition): Modifier {
    val colors = MaterialTheme.colorScheme
    val fill = when (position) {
        ComputerGroupRowPosition.ONLY -> HomeGroupShape
        ComputerGroupRowPosition.FIRST -> RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp)
        ComputerGroupRowPosition.LAST -> RoundedCornerShape(bottomStart = 4.dp, bottomEnd = 4.dp)
        ComputerGroupRowPosition.MIDDLE -> RoundedCornerShape(0.dp)
    }
    return clip(fill)
        // Same tint as a half-transparent surface, but opaque: the backdrop's pixels
        // must not show through behind computer names.
        .background(androidx.compose.ui.graphics.lerp(colors.background, colors.surfaceContainerLow, 0.5f))
        .drawBehind {
            drawComputerGroupChrome(position, colors.outlineVariant.copy(alpha = 0.7f), colors.outlineVariant.copy(alpha = 0.5f))
        }
}

private val GroupOutlineWidth = 1.dp
private val GroupCornerRadius = 4.dp

private fun DrawScope.drawComputerGroupChrome(position: ComputerGroupRowPosition, outline: Color, divider: Color) {
    val stroke = GroupOutlineWidth.toPx()
    val inset = stroke / 2
    val left = inset
    val top = inset
    val right = size.width - inset
    val bottom = size.height - inset
    val radius = (GroupCornerRadius.toPx() - inset).coerceAtLeast(0f)
    val roundTop = position == ComputerGroupRowPosition.ONLY || position == ComputerGroupRowPosition.FIRST
    val roundBottom = position == ComputerGroupRowPosition.ONLY || position == ComputerGroupRowPosition.LAST
    val path = Path()
    if (roundTop) {
        path.moveTo(left + radius, top)
        path.lineTo(right - radius, top)
        path.quadraticTo(right, top, right, top + radius)
    }
    path.moveTo(right, if (roundTop) top + radius else top)
    path.lineTo(right, if (roundBottom) bottom - radius else bottom)
    if (roundBottom) {
        path.quadraticTo(right, bottom, right - radius, bottom)
        path.lineTo(left + radius, bottom)
        path.quadraticTo(left, bottom, left, bottom - radius)
    }
    path.moveTo(left, if (roundBottom) bottom - radius else bottom)
    path.lineTo(left, if (roundTop) top + radius else top)
    if (roundTop) {
        path.quadraticTo(left, top, left + radius, top)
    }
    drawPath(path, outline, style = Stroke(width = stroke))
    if (position == ComputerGroupRowPosition.FIRST || position == ComputerGroupRowPosition.MIDDLE) {
        drawLine(divider, Offset(left, bottom), Offset(right, bottom), strokeWidth = stroke)
    }
}

/**
 * ⌘K / Ctrl+K opens search from anywhere on the home screen. Clicking empty space or
 * non-focusable content (like the logo) restores focus, so the shortcut keeps working.
 */
internal fun Modifier.homeSearchShortcut(onSearch: (() -> Unit)?, onTypeToSearch: ((String) -> Unit)? = null): Modifier = composed {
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
    }.onKeyEvent { event ->
        // Like a launcher: typing a name on the home screen starts searching for it.
        // This runs after focused children, so text fields keep their own typing.
        val typed = typeToSearchCharacter(event) ?: return@onKeyEvent false
        onTypeToSearch?.invoke(typed) != null
    }.focusable()
}

/** The character a bare key press types, when it can start a computer search. */
internal fun typeToSearchCharacter(event: KeyEvent): String? {
    if (event.type != KeyEventType.KeyDown || event.isCtrlPressed || event.isMetaPressed || event.isAltPressed) return null
    val code = event.utf16CodePoint
    if (code <= 0 || code > 0xFFFF) return null
    val char = code.toChar()
    return char.toString().takeIf { char.isLetterOrDigit() }
}

/**
 * One home on every size: a heading with the two things you do here (find, add),
 * then one list of computers. Tapping a computer connects; everything else is in its options.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OmarchyHome(
    hosts: List<RemoteHost>,
    onAdd: () -> Unit,
    onConnect: (RemoteHost) -> Unit,
    modifier: Modifier = Modifier,
    onRename: (RemoteHost) -> Unit = {},
    onRemove: (RemoteHost) -> Unit = {},
    reachability: Map<String, HostOnlineStatus> = emptyMap(),
    otherComputers: LazyListScope.(offset: Int, count: Int) -> Unit = { _, _ -> },
    otherComputerCount: Int = 0,
    footer: LazyListScope.() -> Unit = {},
    onSearch: (() -> Unit)? = null,
    onOpenCompanion: ((RemoteHost) -> Unit)? = null,
    onSetTransport: ((RemoteHost, TransportPreference) -> Unit)? = null,
    transportOverrides: Map<String, TransportPreference> = emptyMap(),
    defaultTransport: TransportPreference = TransportPreference.AUTO,
    desktopLayout: Boolean = false,
    /** Opens Add computer on its ID-or-address page: the AnyDesk path, one click from first run. */
    onEnterId: (() -> Unit)? = null,
    /** True while the first look for computers on this network is running. */
    discovering: Boolean = false,
    /** Where the list's Add lives once there are computers; the empty state always has its own. */
    addPlacement: HomeAddPlacement = HomeAddPlacement.Heading,
    /** Saved computers are still being read: an empty list doesn't mean there are none. */
    loading: Boolean = false,
    /** Two-pane Home: a row click shows that computer's details instead of connecting. */
    onSelect: ((RemoteHost) -> Unit)? = null,
    selectedHostId: String? = null,
    onRefresh: () -> Unit = {},
) {
    val isEmpty = hosts.isEmpty() && otherComputerCount == 0
    val gutter = if (desktopLayout) 40.dp else 16.dp
    PullToRefreshBox(isRefreshing = discovering, onRefresh = onRefresh, modifier = modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = gutter,
                end = gutter,
                top = if (desktopLayout) 48.dp else 20.dp,
                // A floating Add sits over the list's end; leave room so the last row clears it.
                bottom = when {
                    desktopLayout -> 40.dp
                    addPlacement == HomeAddPlacement.Floating -> 104.dp
                    else -> 32.dp
                },
            ),
            verticalArrangement = if (isEmpty) Arrangement.Center else Arrangement.Top,
            horizontalAlignment = if (isEmpty) Alignment.CenterHorizontally else Alignment.Start,
        ) {
            // Nothing at all while saved computers load (a moment at launch): "No computers yet"
            // flashing before the list would be false.
            if (isEmpty && loading) return@LazyColumn
            if (isEmpty) {
                // While the first scan runs, say so: "No computers yet" would be wrong a second later.
                item(key = "empty") {
                    androidx.compose.animation.Crossfade(discovering, label = "empty-home") { looking ->
                        if (looking) LookingHome(onAdd) else EmptyHome(onAdd = onAdd, onEnterId = onEnterId)
                    }
                }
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
                        // 48dp and a 20dp glyph, like the bar's Share and Settings above it.
                        IconButton(onClick = onSearch, modifier = Modifier.size(48.dp)) {
                            Icon(
                                OmarchyHomeIcons.Search,
                                contentDescription = stringResource(Res.string.home_search_computers),
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                    }
                    if (addPlacement == HomeAddPlacement.Heading) {
                        AddComputerButton(
                            onAdd,
                            label = stringResource(if (desktopLayout) Res.string.ux_add_computer else Res.string.ux_add),
                        )
                    }
                }
            }
            // One computer group; every row is its own keyed item inside it (see
            // [computerGroupRow]) so data changes reuse rows instead of rebuilding the group.
            items(count = hosts.size, key = { hosts[it].id }) { index ->
                val host = hosts[index]
                LuminaHostRow(
                    host = host,
                    status = reachability[host.id],
                    desktopLayout = desktopLayout,
                    onConnect = { onSelect?.invoke(host) ?: onConnect(host) },
                    selected = onSelect != null && host.id == selectedHostId,
                    onRename = { onRename(host) },
                    onRemove = { onRemove(host) },
                    onOpenCompanion = onOpenCompanion?.takeUnless {
                        host.capabilities.transport ==
                            com.lumina.domain.model.TransportType.GLIFF
                    }
                        ?.let { open -> { open(host) } },
                    transport = transportOverrides[host.id] ?: defaultTransport,
                    onSetTransport = onSetTransport
                        ?.takeUnless {
                            isVncHostId(host.id) ||
                                isRdpHostId(host.id) ||
                                host.capabilities.transport == com.lumina.domain.model.TransportType.GLIFF
                        }
                        ?.let { set -> { preference: TransportPreference -> set(host, preference) } },
                    modifier = Modifier
                        .fillMaxWidth()
                        .computerGroupRow(computerGroupRowPosition(index, hosts.size + otherComputerCount)),
                )
            }
            otherComputers(hosts.size, hosts.size + otherComputerCount)
            footer()
        }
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
    modifier: Modifier = Modifier,
    selected: Boolean = false,
) {
    val l10nSunshine = stringResource(Res.string.home_sunshine)
    val nearby = host.presence.discoverySighting == DiscoverySighting.MDNS
    val available = nearby || host.online || status?.online == true
    val lastSeen = status?.lastSeenEpochMs.takeUnless { available }
    val where = when {
        lastSeen != null -> stringResource(Res.string.home_status_last_seen, localizedLastSeenLabel(lastSeen))
        else -> homeConnectionPathLabel(host, available)
    }
    val sunshine = host.id.startsWith("sunshine://")
    ComputerConnectionRow(
        title = com.lumina.ui.text.computerDisplayName(host.displayName),
        // Sunshine alone doesn't tell us the operating system, so show the address instead.
        subtitle = if (sunshine) {
            stringResource(Res.string.home_value_pair, host.address ?: host.id.removePrefix("sunshine://"), where)
        } else {
            stringResource(Res.string.home_value_pair, friendlyPlatformLabel(host).asString(), where)
        },
        badge = when {
            sunshine -> l10nSunshine
            host.capabilities.transport == com.lumina.domain.model.TransportType.GLIFF -> stringResource(Res.string.add_gliff)
            else -> null
        },
        tone = if (available) ComputerRowTone.Ready else ComputerRowTone.Quiet,
        desktopLayout = desktopLayout,
        modifier = modifier,
        onConnect = onConnect,
        onEdit = onRename,
        onRemove = onRemove,
        editLabel = stringResource(Res.string.ux_rename),
        icon = host.homeDeviceIcon(),
        selected = selected,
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

/** Where Home's Add button goes once there are computers to list. */
internal enum class HomeAddPlacement { Heading, Floating, Toolbar }

/**
 * Add on Android phones: the same Omarchy button, larger and floating at the bottom end,
 * where the thumb already is. A hard shadow keeps it readable over the rows it covers.
 */
@Composable
internal fun FloatingAddComputerButton(onAdd: () -> Unit, modifier: Modifier = Modifier, expanded: Boolean = true) {
    val label = stringResource(Res.string.ux_add_computer)
    OmarchyButton(
        onClick = onAdd,
        shape = HomeGroupShape,
        modifier = modifier
            .heightIn(min = 56.dp)
            .widthIn(min = 56.dp)
            .shadow(6.dp, HomeGroupShape)
            .semantics { if (!expanded) contentDescription = label },
        contentPadding = if (expanded) {
            PaddingValues(start = 18.dp, end = 22.dp, top = 14.dp, bottom = 14.dp)
        } else {
            PaddingValues(16.dp)
        },
    ) {
        Icon(OmarchyHomeIcons.Add, null, Modifier.size(20.dp))
        // Folds to its icon while a list moves under it, as Material's extended FAB does.
        androidx.compose.animation.AnimatedVisibility(
            visible = expanded,
            enter = androidx.compose.animation.expandHorizontally() + androidx.compose.animation.fadeIn(),
            exit = androidx.compose.animation.shrinkHorizontally() + androidx.compose.animation.fadeOut(),
        ) {
            Row {
                Spacer(Modifier.width(10.dp))
                Text(
                    label,
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = 0.sp,
                    ),
                    maxLines = 1,
                )
            }
        }
    }
}

/** Home's Add computer button; Saved computers wears the same one. */
@Composable
internal fun AddComputerButton(onAdd: () -> Unit, label: String, modifier: Modifier = Modifier) {
    OmarchyButton(
        onClick = onAdd,
        shape = HomeGroupShape,
        modifier = modifier.heightIn(min = 44.dp),
        contentPadding = PaddingValues(start = 14.dp, end = 16.dp, top = 10.dp, bottom = 10.dp),
    ) {
        Icon(OmarchyHomeIcons.Add, null, Modifier.size(16.dp))
        Spacer(Modifier.width(8.dp))
        Text(
            label,
            style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.sp),
        )
    }
}

/** The first moments: Lumina is looking on this network, and computers appear as they answer. */
@Composable
private fun LookingHome(onAdd: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.widthIn(max = 420.dp).fillMaxWidth().padding(vertical = 40.dp, horizontal = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Three squares lighting in turn, the pixel language of the wordmark.
        val phase by androidx.compose.animation.core.rememberInfiniteTransition(label = "looking").animateFloat(
            initialValue = 0f,
            targetValue = 2.999f,
            androidx.compose.animation.core.infiniteRepeatable(
                androidx.compose.animation.core.tween(1200, easing = androidx.compose.animation.core.LinearEasing),
            ),
            label = "looking-phase",
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            repeat(3) { index ->
                val lit = phase.toInt() == index
                Box(Modifier.size(12.dp).background(if (lit) colors.primary else colors.primary.copy(alpha = 0.25f)))
            }
        }
        Spacer(Modifier.height(24.dp))
        Text(
            stringResource(Res.string.ui_looking_for_computers_992004),
            style = MaterialTheme.typography.headlineMedium.copy(
                fontSize = 26.sp,
                lineHeight = 32.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = (-0.6).sp,
            ),
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(Res.string.ui_on_this_network_and_your_tailnet_they_show_up_d3ded9),
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, letterSpacing = 0.sp),
            color = colors.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(20.dp))
        OmarchyTextButton(onClick = onAdd, modifier = Modifier.heightIn(min = 44.dp)) {
            Text(
                stringResource(Res.string.ui_add_one_by_address_or_id_df7951),
                style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, letterSpacing = 0.sp),
            )
        }
    }
}

/** First run: one clear action. Add computer covers nearby, an address, and setting one up. */
@Composable
private fun EmptyHome(onAdd: () -> Unit, onEnterId: (() -> Unit)? = null) {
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
            style = MaterialTheme.typography.headlineMedium.copy(
                fontSize = 26.sp,
                lineHeight = 32.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = (-0.6).sp,
            ),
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
        if (onEnterId != null) {
            Spacer(Modifier.height(4.dp))
            OmarchyTextButton(onClick = onEnterId, modifier = Modifier.heightIn(min = 44.dp)) {
                Text(
                    stringResource(Res.string.ui_have_a_lumina_id_type_it_in_52e6e3),
                    style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, letterSpacing = 0.sp),
                )
            }
        }
    }
}

@Composable
internal fun homeConnectionPathLabel(host: RemoteHost, available: Boolean = false): String = stringResource(
    when {
        host.presence.discoverySighting == DiscoverySighting.MDNS -> Res.string.ux_path_nearby
        // Presence, not a route: the device was seen in the tailnet, and Lumina
        // was never verified there.
        isTailnetCandidate(host) -> Res.string.ux_path_tailnet_candidate
        host.path == ConnectivityPath.TAILSCALE -> Res.string.ux_path_tailscale
        host.path == ConnectivityPath.WIREGUARD -> Res.string.ux_path_private
        host.path == ConnectivityPath.RELAY -> Res.string.ux_path_internet
        host.path == ConnectivityPath.DIRECT_P2P -> Res.string.ux_path_direct
        // Beside a green dot, "Saved address" reads as a state; say what the dot means.
        available -> Res.string.ux_status_online
        else -> Res.string.ux_path_saved
    },
)
