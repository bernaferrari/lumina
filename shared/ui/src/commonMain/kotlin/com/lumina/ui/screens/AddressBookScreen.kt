package com.lumina.ui.screens

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.domain.model.Platform
import com.lumina.domain.model.SavedHost
import com.lumina.domain.repository.SavedProfileFailure
import com.lumina.domain.repository.UnreadableSavedProfile
import com.lumina.ui.components.ConnectionFormField
import com.lumina.ui.components.LuminaConnectionDialog
import com.lumina.ui.components.LuminaExpressiveDialog
import com.lumina.ui.components.LuminaSearchField
import com.lumina.ui.components.OmarchyButton
import com.lumina.ui.components.home.AddComputerButton
import com.lumina.ui.components.home.AddComputerFlow
import com.lumina.ui.components.home.AddComputerOutcome
import com.lumina.ui.components.home.ComputerConnectionRow
import com.lumina.ui.components.home.ComputerRowTone
import com.lumina.ui.components.home.RdpMachineRow
import com.lumina.ui.components.home.VncMachineRow
import com.lumina.ui.components.home.computerGroupRow
import com.lumina.ui.components.home.computerGroupRowPosition
import com.lumina.ui.components.home.rememberAddComputerFlowState
import com.lumina.ui.navigation.LocalNativeNavigation
import com.lumina.ui.navigation.PageToolbarCommand
import com.lumina.ui.platform.SavedComputersAddPlacement
import com.lumina.ui.platform.savedComputersAddPlacement
import com.lumina.ui.res.*
import com.lumina.ui.text.asString
import com.lumina.ui.text.fill
import com.lumina.ui.viewmodel.HomeViewModel
import com.lumina.ui.viewmodel.friendlyPlatformLabel
import org.jetbrains.compose.resources.stringResource

/**
 * Saved computers: every computer in the address book (and saved VNC and Remote Desktop
 * connections), to connect, edit or remove, and Add. Add sits where each platform expects it
 * ([SavedComputersAddPlacement]); with no computers yet the empty state's own button is the
 * one way to add. Add is Home's own flow ([AddComputerFlow]), ending with the computer saved
 * here instead of opened.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AddressBookScreen(
    onBack: () -> Unit,
    viewModel: HomeViewModel,
    addPlacement: SavedComputersAddPlacement = savedComputersAddPlacement,
) {
    val state by viewModel.container.stateFlow.collectAsState()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val listState = rememberLazyListState()

    var query by rememberSaveable { mutableStateOf("") }
    val addFlow = rememberAddComputerFlowState()
    var editingHostId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDeleteId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDeleteVncId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDeleteRdpId by rememberSaveable { mutableStateOf<String?>(null) }
    // The dialogs re-resolve their host from the book, so only the id is saved.
    val editing = editingHostId?.let { id -> state.addressBook.firstOrNull { it.id == id } }
    val pendingDelete = pendingDeleteId?.let { id -> state.addressBook.firstOrNull { it.id == id } }
    val pendingDeleteVnc = pendingDeleteVncId?.let { id -> state.vncMachines.firstOrNull { it.id == id } }
    val pendingDeleteRdp = pendingDeleteRdpId?.let { id -> state.rdpMachines.firstOrNull { it.id == id } }
    val hostReachability by viewModel.hostReachability.collectAsState()
    val openAdd = {
        viewModel.clearSupportCodeFeedback()
        addFlow.show()
    }

    // iOS 26: the system draws the bar, its title, back button and "+"; taps on "+" arrive here.
    val native = LocalNativeNavigation.current
    if (native != null) {
        LaunchedEffect(native) {
            native.pageCommands.collect { command ->
                when (command) {
                    PageToolbarCommand.ADD_COMPUTER -> openAdd()
                }
            }
        }
    }
    val placement = if (native != null) SavedComputersAddPlacement.SystemToolbar else addPlacement
    val hosts = state.addressBook
    val savedCount = hosts.size + state.vncMachines.size + state.rdpMachines.size
    // With nothing saved the empty state's Add is the only one, so the page's own steps aside.
    val pageAdd = placement.takeIf { savedCount > 0 }
    // The app's snackbar rises above the floating Add instead of covering it.
    val snackbarClearance = com.lumina.ui.components.LocalSnackbarClearance.current
    if (snackbarClearance != null && pageAdd == SavedComputersAddPlacement.Floating) {
        androidx.compose.runtime.DisposableEffect(snackbarClearance) {
            snackbarClearance.value = 72.dp
            onDispose { snackbarClearance.value = 0.dp }
        }
    }
    // The system bar's "+" too: Swift shows it only while there is a list to add to.
    if (native != null) {
        val hasHosts = savedCount > 0
        LaunchedEffect(native, hasHosts) { native.onPageToolbarVisible(hasHosts) }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize().nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            // Its page is laid out below the system bar, so the default insets apply as-is.
            if (native != null) return@Scaffold
            TopAppBar(
                title = { Text(stringResource(Res.string.ui_saved_computers_206ac1)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            com.lumina.ui.components.home.OmarchyHomeIcons.Back,
                            contentDescription = stringResource(Res.string.ab_back_cd),
                        )
                    }
                },
                actions = {
                    when (pageAdd) {
                        SavedComputersAddPlacement.TopBarIcon -> IconButton(
                            onClick = openAdd,
                            modifier = Modifier.testTag(SAVED_COMPUTERS_ADD_TAG),
                        ) {
                            Icon(
                                com.lumina.ui.components.home.OmarchyHomeIcons.Add,
                                contentDescription = stringResource(Res.string.ux_add_computer),
                            )
                        }
                        // Desktop's Add sits beside the search, on the list's own edge (as on Home),
                        // not in the far corner of a wide window.
                        else -> Unit
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        },
        floatingActionButton = {
            if (pageAdd == SavedComputersAddPlacement.Floating) {
                // Folds to its icon while the list moves, so it covers less of the rows.
                val expanded by remember { derivedStateOf { !listState.isScrollInProgress } }
                // Home's floating Add, so the two pages wear one button.
                com.lumina.ui.components.home.FloatingAddComputerButton(
                    onAdd = openAdd,
                    expanded = expanded,
                    modifier = Modifier.testTag(SAVED_COMPUTERS_ADD_TAG),
                )
            }
        },
    ) { padding ->
        // The bottom inset (home indicator, navigation bar) pads the scrolling content, not the
        // page: rows scroll under it to the window's edge instead of stopping short above it.
        val layoutDirection = LocalLayoutDirection.current
        val pagePadding = Modifier.padding(
            start = padding.calculateStartPadding(layoutDirection),
            top = padding.calculateTopPadding(),
            end = padding.calculateEndPadding(layoutDirection),
        )
        val bottomInset = padding.calculateBottomPadding()
        val readFailed = state.vncReadFailed || state.rdpReadFailed
        if (savedCount == 0 && !readFailed && state.unreadableSavedProfiles.isEmpty() && state.machinesLoaded) {
            SavedComputersEmpty(
                onAdd = openAdd,
                modifier = Modifier.fillMaxSize().then(pagePadding).padding(bottom = bottomInset),
            )
        } else {
            androidx.compose.foundation.layout.BoxWithConstraints(
                Modifier.fillMaxSize().then(pagePadding),
                contentAlignment = Alignment.TopCenter,
            ) {
                val desktopLayout = maxWidth >= 840.dp
                LazyColumn(
                    state = listState,
                    modifier = Modifier.widthIn(max = 760.dp).fillMaxSize(),
                    contentPadding =
                    androidx.compose.foundation.layout.PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = 8.dp,
                        // Room for the floating Add, so the last row clears it.
                        bottom = bottomInset + if (pageAdd == SavedComputersAddPlacement.Floating) 96.dp else 24.dp,
                    ),
                ) {
                    if (readFailed) {
                        item {
                            SavedMachineReadError(state.vncReadFailed, state.rdpReadFailed) { viewModel.reloadSavedMachines() }
                        }
                    }
                    items(state.unreadableSavedProfiles, key = { "unreadable-profile-${it.id}" }) { failure ->
                        UnreadableProfileRow(failure, openAdd)
                    }
                    item {
                        Row(
                            Modifier.padding(bottom = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            LuminaSearchField(
                                query = query,
                                onQueryChange = { query = it },
                                label = stringResource(Res.string.ui_find_a_computer_8d3410),
                                modifier = Modifier.weight(1f),
                            )
                            if (pageAdd == SavedComputersAddPlacement.Header) {
                                // As tall as the search beside it, so the two read as one row.
                                AddComputerButton(
                                    onAdd = openAdd,
                                    label = stringResource(Res.string.ux_add_computer),
                                    modifier = Modifier.heightIn(min = 56.dp).testTag(SAVED_COMPUTERS_ADD_TAG),
                                )
                            }
                        }
                    }
                    fun matches(vararg text: String) = query.isBlank() || text.any { it.contains(query, true) }
                    val matchingHosts = hosts.filter { matches(it.displayName, it.notes, it.hostId) }
                    val matchingVnc = state.vncMachines.filter { matches(it.name, it.host) }
                    val matchingRdp = state.rdpMachines.filter { matches(it.name, it.host) }
                    val matchCount = matchingHosts.size + matchingVnc.size + matchingRdp.size
                    if (matchCount == 0 && !readFailed && state.machinesLoaded) {
                        item {
                            Text(
                                stringResource(Res.string.ui_no_computers_match_your_search_103c5f),
                                modifier = Modifier.padding(16.dp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    // One grouped list with hairlines between rows, and the same rows as Home's computers.
                    itemsIndexed(matchingHosts, key = { _, host -> host.id }) { index, host ->
                        val known = (state.hosts + state.savedHosts).firstOrNull { it.id == host.hostId }
                        SavedHostRow(
                            host = host,
                            online = known?.online == true || hostReachability[host.hostId]?.online == true,
                            desktopLayout = desktopLayout,
                            modifier = Modifier.computerGroupRow(computerGroupRowPosition(index, matchCount)),
                            onConnect = { viewModel.connectToSavedHost(host) },
                            onEdit = { editingHostId = host.id },
                            onDelete = { pendingDeleteId = host.id },
                        )
                    }
                    itemsIndexed(matchingVnc, key = { _, machine -> "vnc-${machine.id}" }) { index, machine ->
                        Box(Modifier.fillMaxWidth().computerGroupRow(computerGroupRowPosition(matchingHosts.size + index, matchCount))) {
                            VncMachineRow(
                                machine = machine,
                                onConnect = { viewModel.connectToVncMachine(machine) },
                                onWake = machine.wakeMacAddress?.let { { viewModel.wakeVncMachine(machine) } },
                                onEdit = { addFlow.editingVncId = machine.id },
                                onRemove = { pendingDeleteVncId = machine.id },
                                desktopLayout = desktopLayout,
                            )
                        }
                    }
                    itemsIndexed(matchingRdp, key = { _, machine -> "rdp-${machine.id}" }) { index, machine ->
                        val position = computerGroupRowPosition(matchingHosts.size + matchingVnc.size + index, matchCount)
                        Box(Modifier.fillMaxWidth().computerGroupRow(position)) {
                            RdpMachineRow(
                                machine = machine,
                                onConnect = { viewModel.connectToRdpMachine(machine) },
                                onWake = machine.wakeMacAddress?.let { { viewModel.wakeRdpMachine(machine) } },
                                onEdit = { addFlow.editingRdpId = machine.id },
                                onRemove = { pendingDeleteRdpId = machine.id },
                                desktopLayout = desktopLayout,
                            )
                        }
                    }
                }
            }
        }
    }

    AddComputerFlow(addFlow, viewModel, AddComputerOutcome.Save)

    editing?.let { host ->
        AddressBookEntryDialog(
            hostId = host.hostId,
            initialDisplayName = host.displayName,
            initialPlatform = host.platform,
            initialNotes = host.notes,
            onDismiss = { editingHostId = null },
            onConfirm = { name, platform, notes ->
                viewModel.updateSavedHost(host.copy(displayName = name.ifBlank { host.displayName }, platform = platform, notes = notes))
                editingHostId = null
            },
        )
    }

    pendingDelete?.let { host ->
        LuminaExpressiveDialog(
            visible = true,
            onDismiss = { pendingDeleteId = null },
            title = stringResource(Res.string.ab_remove_title, com.lumina.ui.text.computerDisplayName(host.displayName)),
            confirmLabel = stringResource(Res.string.remove),
            destructive = true,
            onConfirm = {
                viewModel.removeFromAddressBook(host.id)
                pendingDeleteId = null
            },
        ) {
            Text(
                stringResource(Res.string.ab_remove_desc),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    pendingDeleteVnc?.let { machine ->
        LuminaExpressiveDialog(
            visible = true,
            onDismiss = { pendingDeleteVncId = null },
            title = stringResource(Res.string.screens_remove).fill(machine.name),
            confirmLabel = stringResource(Res.string.screens_remove_2),
            destructive = true,
            onConfirm = {
                viewModel.deleteVncMachine(machine)
                pendingDeleteVncId = null
            },
        ) {
            Text(stringResource(Res.string.ui_this_removes_the_saved_vnc_connection_and_its_0486e3))
        }
    }

    pendingDeleteRdp?.let { machine ->
        LuminaExpressiveDialog(
            visible = true,
            onDismiss = { pendingDeleteRdpId = null },
            title = stringResource(Res.string.screens_remove).fill(machine.name),
            confirmLabel = stringResource(Res.string.screens_remove_2),
            destructive = true,
            onConfirm = {
                viewModel.deleteRdpMachine(machine)
                pendingDeleteRdpId = null
            },
        ) {
            Text(stringResource(Res.string.ui_this_removes_the_saved_rdp_connection_and_its_cab35c))
        }
    }
}

/** Nothing saved yet: what this page is for, and the one button that fills it. Home's empty state, smaller. */
@Composable
private fun SavedComputersEmpty(onAdd: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.padding(horizontal = 32.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(56.dp)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(4.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                com.lumina.ui.components.home.OmarchyHomeIcons.Computer,
                contentDescription = null,
                modifier = Modifier.size(24.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
        }
        Spacer(Modifier.height(20.dp))
        Text(
            stringResource(Res.string.ab_no_saved),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            stringResource(Res.string.ab_no_saved_desc),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 320.dp),
        )
        Spacer(Modifier.height(24.dp))
        AddComputerButton(
            onAdd = onAdd,
            label = stringResource(Res.string.ux_add_computer),
            modifier = Modifier.testTag(SAVED_COMPUTERS_EMPTY_ADD_TAG),
        )
    }
}

/** Test tag of the page's own Add (floating, top bar or header), when it shows. */
internal const val SAVED_COMPUTERS_ADD_TAG = "saved-computers-add"

/** Test tag of the empty state's Add. */
internal const val SAVED_COMPUTERS_EMPTY_ADD_TAG = "saved-computers-empty-add"

/** A saved computer, drawn as Home draws its computers: the same row, dot, detail and options. */
@Composable
private fun SavedHostRow(
    host: SavedHost,
    online: Boolean,
    desktopLayout: Boolean,
    onConnect: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // An entry saved from an address doesn't know its operating system ("Web" is that
    // unknown): its address or ID says more about which computer it is.
    val platform = if (host.platform == Platform.WEB) host.hostId else friendlyPlatformLabel(host.platform).asString()
    ComputerConnectionRow(
        title = com.lumina.ui.text.computerDisplayName(host.displayName),
        subtitle = if (host.notes.isBlank()) platform else stringResource(Res.string.home_value_pair, platform, host.notes),
        tone = if (online) ComputerRowTone.Ready else ComputerRowTone.Quiet,
        onConnect = onConnect,
        onEdit = onEdit,
        onRemove = onDelete,
        editLabel = stringResource(Res.string.ab_edit_title),
        desktopLayout = desktopLayout,
        icon = com.lumina.ui.components.home.platformDeviceIcon(host.platform, host.displayName),
        modifier = modifier,
    )
}

/** [Platform] saved through its enum name, so a choice outlives recomposition. */
private val platformSaver = Saver<Platform, String>(
    save = { it.name },
    restore = { runCatching { Platform.valueOf(it) }.getOrDefault(Platform.WEB) },
)

/**
 * Edits a saved computer: the name it goes by, a note, and what kind of computer it is. Its
 * ID or address shows for reference; adding a computer goes through Add computer instead.
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AddressBookEntryDialog(
    hostId: String,
    initialDisplayName: String,
    initialPlatform: Platform,
    initialNotes: String,
    onDismiss: () -> Unit,
    onConfirm: (displayName: String, platform: Platform, notes: String) -> Unit,
) {
    var name by rememberSaveable(hostId) { mutableStateOf(initialDisplayName) }
    var notes by rememberSaveable(hostId) { mutableStateOf(initialNotes) }
    var platform by rememberSaveable(hostId, stateSaver = platformSaver) { mutableStateOf(initialPlatform) }

    LuminaConnectionDialog(
        onDismiss = onDismiss,
        title = stringResource(Res.string.ab_edit_title),
        footer = {
            OmarchyButton(
                onClick = { onConfirm(name.trim(), platform, notes.trim()) },
                enabled = name.isNotBlank(),
                modifier = Modifier.heightIn(min = 48.dp),
                shape = RoundedCornerShape(4.dp),
            ) { Text(stringResource(Res.string.save)) }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            ConnectionFormField(
                value = hostId,
                onValueChange = {},
                label = stringResource(Res.string.ab_device_id),
                singleLine = true,
                enabled = false,
                modifier = Modifier.fillMaxWidth(),
            )
            ConnectionFormField(
                autoFocus = true,
                value = name,
                onValueChange = { name = it },
                label = stringResource(Res.string.ab_display_name),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            ConnectionFormField(
                value = notes,
                onValueChange = { notes = it },
                label = stringResource(Res.string.ab_notes_optional),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Text(
                    stringResource(Res.string.ab_platform),
                    style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Platform.entries.forEach { p ->
                        com.lumina.ui.components.settings.SettingsChoice(
                            selected = p == platform,
                            onClick = { platform = p },
                            modifier = Modifier.border(
                                1.dp,
                                if (p == platform) {
                                    MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)
                                } else {
                                    MaterialTheme.colorScheme.outlineVariant
                                },
                                RoundedCornerShape(4.dp),
                            ),
                        ) {
                            Text(friendlyPlatformLabel(p).asString(), style = MaterialTheme.typography.labelLarge.copy(fontSize = 12.sp))
                        }
                    }
                }
            }
        }
    }
}


@Composable
private fun SavedMachineReadError(vncFailed: Boolean, rdpFailed: Boolean, onRetry: () -> Unit) {
    val source = when {
        vncFailed && rdpFailed -> "VNC and RDP"
        vncFailed -> "VNC"
        else -> "RDP"
    }
    Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(Res.string.saved_computer_read_error, source), Modifier.weight(1f))
        com.lumina.ui.components.OmarchyTextButton(onClick = onRetry) {
            Text(stringResource(Res.string.ux_try_again))
        }
    }
}


@Composable
private fun UnreadableProfileRow(profile: UnreadableSavedProfile, onPair: () -> Unit) {
    val message = when (profile.reason) {
        SavedProfileFailure.InvalidRecord -> Res.string.saved_profile_bad_record
        SavedProfileFailure.CredentialUnavailable -> Res.string.saved_profile_credential_unavailable
    }
    Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(message, profile.name), Modifier.weight(1f))
        com.lumina.ui.components.OmarchyTextButton(onClick = onPair) {
            Text(stringResource(Res.string.saved_profile_pair_again))
        }
    }
}
