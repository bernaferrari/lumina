package com.lumina.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.RemoteHost
import com.lumina.domain.model.availableIn
import com.lumina.ui.components.LuminaExpressiveDialog
import com.lumina.ui.components.LuminaInvitationSheet
import com.lumina.ui.components.LuminaLoadingIndicator
import com.lumina.ui.components.LuminaOmarchyBackdrop
import com.lumina.ui.components.LuminaRenameHostDialog
import com.lumina.ui.components.home.ComputerDetailsPane
import com.lumina.ui.components.home.ComputerSearchDialog
import com.lumina.ui.components.home.ComputerSearchEntry
import com.lumina.ui.components.home.FloatingAddComputerButton
import com.lumina.ui.components.home.HomeAddPlacement
import com.lumina.ui.components.home.LuminaHomeBar
import com.lumina.ui.components.home.OmarchyHome
import com.lumina.ui.components.home.RdpMachineRow
import com.lumina.ui.components.home.VncMachineRow
import com.lumina.ui.components.home.computerGroupRow
import com.lumina.ui.components.home.computerGroupRowPosition
import com.lumina.ui.components.home.computerSearchEntry
import com.lumina.ui.components.home.homeSearchShortcut
import com.lumina.ui.components.session.ReceivedFilesHistoryDialog
import com.lumina.ui.components.session.RecordingsHomeEntry
import com.lumina.ui.components.session.SessionRecordingPlayer
import com.lumina.ui.components.session.SessionRecordingsSheet
import com.lumina.ui.platform.HostModeButton
import com.lumina.ui.platform.ReceivedFilesHistory
import com.lumina.ui.platform.SessionRecording
import com.lumina.ui.platform.TrackInteractionSurface
import com.lumina.ui.platform.canRevealReceivedFiles
import com.lumina.ui.platform.floatingAddOnCompact
import com.lumina.ui.platform.hostSharingAvailable
import com.lumina.ui.platform.listSessionRecordings
import com.lumina.ui.platform.requestHostOnboarding
import com.lumina.ui.platform.showReceivedFiles
import com.lumina.ui.platform.writeClipboardText
import com.lumina.ui.res.*
import com.lumina.ui.res.home_device_kind
import com.lumina.ui.text.asString
import com.lumina.ui.text.fill
import com.lumina.ui.viewmodel.HomeViewModel
import com.lumina.ui.viewmodel.friendlyPlatformLabel
import com.lumina.ui.viewmodel.homeComputers
import com.lumina.ui.viewmodel.isTailnetCandidate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject

/**
 * One sheet, one action. The title is the largest text; one plain sentence says what happens;
 * Start sharing is the only button. ✕, Back and a tap outside all close it the same animated way.
 */
@Composable
private fun AndroidShareOnboarding(onDismiss: () -> Unit) {
    com.lumina.ui.components.LuminaConnectionDialog(
        title = stringResource(Res.string.pio_share_this_device),
        onDismiss = onDismiss,
        footer = null,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(
                stringResource(Res.string.ui_grant_screen_capture_and_remote_control_acces_96fa00),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            HostModeButton(modifier = Modifier.fillMaxWidth())
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun HomeScreen(
    onOpenSettings: () -> Unit = {},
    /** Returns from a session, delivered once (null: this Home never handles them). */
    resumeSignal: com.lumina.ui.navigation.HomeResumeSignal? = null,
    onShowMessage: suspend (String) -> Unit = {},
    viewModel: HomeViewModel = koinInject(),
    receivedFilesHistory: ReceivedFilesHistory = koinInject(),
) {
    val l10nCouldnTOpenReceived = stringResource(Res.string.pio_couldn_t_open_received_files)
    val l10nRemove = stringResource(Res.string.screens_remove)
    val l10nRemove2 = stringResource(Res.string.remove)
    val l10nConnect = stringResource(Res.string.connect)
    val l10nCopied = stringResource(Res.string.ux_copied)
    val l10nInvitationLinkCopied = stringResource(Res.string.screens_invitation_link_copied)
    val l10nVnc = stringResource(Res.string.screens_vnc)
    val l10nRdp = stringResource(Res.string.screens_rdp)
    val state by viewModel.container.stateFlow.collectAsState()
    val receivedFiles by receivedFilesHistory.entries.collectAsState()
    val exportingReceivedFiles by receivedFilesHistory.exportingTokens.collectAsState()
    val receivedRecovery by receivedFilesHistory.recovery.collectAsState()
    var receivedFilesOpen by rememberSaveable { mutableStateOf(false) }
    // homeComputers() rebuilds sets over every host/saved host/machine on each
    // call, and the screen called it three times per recomposition. Remember it
    // on exactly the state slices it reads so unrelated state changes
    // (reachability ticks, discovery status) skip the recompute.
    val computers = remember(state.hosts, state.savedHosts, state.vncMachines, state.rdpMachines) {
        homeComputers(state)
    }

    val hasSearchableComputers = computers.isNotEmpty() ||
        state.vncMachines.isNotEmpty() ||
        state.rdpMachines.isNotEmpty()
    val hostReachability by viewModel.hostReachability.collectAsState()
    TrackInteractionSurface(surface = "screen.home")
    val scope = rememberCoroutineScope()
    if (receivedFilesOpen) {
        ReceivedFilesHistoryDialog(
            entries = receivedFiles,
            exportingTokens = exportingReceivedFiles,
            onSave = if (receivedFilesHistory.saveSupported ||
                receivedFilesHistory.folderSaveSupported
            ) {
                ({ receivedFilesHistory.save(it) })
            } else {
                null
            },
            canSaveEntry = receivedFilesHistory::canSave,
            recovery = receivedRecovery,
            onRecover = { receivedFilesHistory.recoverReceivedFiles() },
            onRetryFinishing = { receivedFilesHistory.retryFinishing() },
            onCancelSave = { receivedFilesHistory.cancelSave(it) },
            onDismissFile = { receivedFilesHistory.dismiss(it) },
            onShowReceivedFiles = if (remember { canRevealReceivedFiles() }) {
                {
                    scope.launch {
                        showReceivedFiles().onFailure {
                            onShowMessage(l10nCouldnTOpenReceived)
                        }
                    }
                }
            } else {
                null
            },
            onClose = { receivedFilesOpen = false },
        )
    }
    var renameHostId by rememberSaveable { mutableStateOf<String?>(null) }
    var renameHostName by rememberSaveable { mutableStateOf("") }
    var pendingDeleteVncId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDeleteRdpId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDeleteHostId by rememberSaveable { mutableStateOf<String?>(null) }
    var showRecordings by rememberSaveable { mutableStateOf(false) }
    var playingRecording by remember { mutableStateOf<SessionRecording?>(null) }
    var recordings by remember { mutableStateOf<List<SessionRecording>>(emptyList()) }
    var showAndroidShareOnboarding by rememberSaveable { mutableStateOf(false) }
    val addFlow = com.lumina.ui.components.home.rememberAddComputerFlowState()
    var showComputerSearch by rememberSaveable { mutableStateOf(false) }
    var selectedHostId by rememberSaveable { mutableStateOf<String?>(null) }
    var searchSeed by rememberSaveable { mutableStateOf("") }
    // Edited and pending entities are kept as ids and re-resolved from state, so the
    // dialogs survive recomposition without saving the objects themselves.
    val pendingDeleteVnc = pendingDeleteVncId?.let { id -> state.vncMachines.firstOrNull { it.id == id } }
    val pendingDeleteRdp = pendingDeleteRdpId?.let { id -> state.rdpMachines.firstOrNull { it.id == id } }
    val pendingDeleteHost = pendingDeleteHostId?.let { id -> computers.firstOrNull { it.id == id } }

    fun openAddComputer(
        nearby: Boolean = false,
        services: Boolean = false,
        address: Boolean = false,
        initialAddress: String = "",
        initialName: String = "",
    ) {
        viewModel.completeOnboarding()
        viewModel.clearSupportCodeFeedback()
        addFlow.show(nearby, services, address, initialAddress, initialName)
    }

    // A tailnet candidate is presence, not a Lumina endpoint: connecting to one
    // offers explicit address entry instead of a session against a guessed port —
    // but its known address and name seed the form, so the person confirms a
    // filled-in address rather than retyping one. Still no auto-connect, no trust.
    fun connectFromHome(host: RemoteHost, companionMode: Boolean = false) {
        if (isTailnetCandidate(host)) {
            openAddComputer(
                address = true,
                initialAddress = host.address.orEmpty(),
                initialName = host.displayName.takeIf { it.isNotBlank() } ?: "",
            )
        } else {
            viewModel.connectToHost(host.id, companionMode)
        }
    }

    val shareThisComputer = { if (!requestHostOnboarding()) showAndroidShareOnboarding = true }

    com.lumina.ui.navigation.ConsumeHomeResume(resumeSignal) { viewModel.onReturnedFromSession() }
    val resumeRevision = resumeSignal?.revision ?: 0

    LaunchedEffect(state.settings.autoFindDevices, resumeRevision) {
        if (state.settings.autoFindDevices) {
            while (true) {
                delay(30_000)
                viewModel.discoverHosts(showErrors = false)
            }
        }
    }

    // Load saved recordings on first show and refresh whenever a session ends
    // (the resume signal is raised on return), since a session may have produced a new capture.
    LaunchedEffect(Unit, resumeRevision) {
        recordings = withContext(Dispatchers.Default) { listSessionRecordings() }
    }

    LuminaRenameHostDialog(
        visible = renameHostId != null,
        currentName = renameHostName,
        onDismiss = { renameHostId = null },
        onConfirm = { name ->
            renameHostId?.let { viewModel.renameSavedHost(it, name) }
            renameHostId = null
        },
    )

    com.lumina.ui.components.home.AddComputerFlow(addFlow, viewModel, com.lumina.ui.components.home.AddComputerOutcome.Open)

    pendingDeleteVnc?.let { machine ->
        LuminaExpressiveDialog(
            visible = true,
            onDismiss = { pendingDeleteVncId = null },
            title = l10nRemove.fill(machine.name),
            confirmLabel = l10nRemove2,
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
            title = l10nRemove.fill(machine.name),
            confirmLabel = l10nRemove2,
            destructive = true,
            onConfirm = {
                viewModel.deleteRdpMachine(machine)
                pendingDeleteRdpId = null
            },
        ) {
            Text(stringResource(Res.string.ui_this_removes_the_saved_rdp_connection_and_its_cab35c))
        }
    }

    pendingDeleteHost?.let { host ->
        LuminaExpressiveDialog(
            visible = true,
            onDismiss = { pendingDeleteHostId = null },
            title = l10nRemove.fill(com.lumina.ui.text.computerDisplayName(host.displayName)),
            confirmLabel = l10nRemove2,
            destructive = true,
            onConfirm = {
                viewModel.removeSavedHost(host.id)
                pendingDeleteHostId = null
            },
        ) {
            Text(stringResource(Res.string.ui_this_removes_the_computer_and_its_stored_cred_5946b7))
        }
    }

    PendingRelayInvitation(state, viewModel)

    LuminaInvitationSheet(
        visible = state.invitationDialogVisible,
        url = state.invitationUrl,
        webUrl = state.invitationWebUrl,
        isLoading = state.isGeneratingInvitation,
        onCopy = { link ->
            writeClipboardText(link, sensitive = true)
            scope.launch {
                // The sheet copies either a link or the (localized) ID text; compare against the links,
                // never against copy, so the toast stays right in every language.
                val copiedLink = link == state.invitationWebUrl || link == state.invitationUrl
                onShowMessage(if (copiedLink) l10nInvitationLinkCopied else l10nCopied)
            }
        },
        onDismiss = { viewModel.closeInvitationDialog() },
        deviceId = state.relayDeviceId,
        password = state.relayDevicePassword,
    )

    if (showComputerSearch) {
        val entries = computers.map { host ->
            host.computerSearchEntry(friendlyPlatformLabel(host).asString(), stringResource(Res.string.home_device_kind)) {
                connectFromHome(host)
            }
        } + state.vncMachines.map { machine ->
            ComputerSearchEntry(
                "vnc:${machine.id}",
                machine.name,
                l10nVnc.fill(machine.host, machine.port),
                onConnect = { viewModel.connectToVncMachine(machine) },
            )
        } + state.rdpMachines.map { machine ->
            ComputerSearchEntry(
                "rdp:${machine.id}",
                machine.name,
                l10nRdp.fill(machine.host, machine.port),
                onConnect = { viewModel.connectToRdpMachine(machine) },
            )
        } + homeLauncherActions(
            onAdd = { openAddComputer() },
            onShare = shareThisComputer.takeIf { hostSharingAvailable },
            onSettings = onOpenSettings,
        ) + homeLauncherThemes(state.settings.accent, state.settings.theme) { accent, mode ->
            viewModel.updateSetting { it.copy(app = it.app.copy(accent = accent, theme = mode)) }
        }
        ComputerSearchDialog(
            entries,
            onDismiss = {
                showComputerSearch = false
                searchSeed = ""
            },
            onAdd = { openAddComputer() },
            initialQuery = searchSeed,
        )
    }

    Box(
        Modifier.fillMaxSize().homeSearchShortcut(
            searchVisible = showComputerSearch,
            onSearch = { showComputerSearch = true },
            onTypeToSearch = { typed ->
                searchSeed = typed
                showComputerSearch = true
            },
        ),
    ) {
        LuminaOmarchyBackdrop {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val desktopLayout = maxWidth >= 840.dp
                // Android phones: Add floats at the bottom, in reach of the thumb. With no
                // computers yet the empty state's own Add button stays the one action instead.
                val floatingAdd = floatingAddOnCompact && maxWidth < 600.dp && hasSearchableComputers
                // iOS 26: the system toolbar holds Share and Settings (and the occasional
                // buttons below), wearing Liquid Glass; its taps arrive as commands.
                val native = com.lumina.ui.navigation.LocalNativeNavigation.current
                val invitationAvailable = !state.relayUrl.isNullOrBlank() && !state.relayDeviceId.isNullOrBlank()
                val receivedAvailable = !(
                    receivedFiles.isEmpty() &&
                        receivedRecovery.pendingCount == 0 &&
                        receivedRecovery.retryableCount == 0
                    )
                if (native != null) {
                    LaunchedEffect(native, receivedAvailable, invitationAvailable) {
                        native.onHomeExtras(receivedAvailable, invitationAvailable)
                    }
                    val toolbarActions = com.lumina.ui.navigation.HomeToolbarActions(
                        add = { openAddComputer() },
                        settings = onOpenSettings,
                        receivedFiles = { receivedFilesOpen = true },
                        invitation = { viewModel.openInvitationDialog() },
                    )
                    val currentToolbarActions by androidx.compose.runtime.rememberUpdatedState(toolbarActions)
                    LaunchedEffect(native) {
                        native.homeCommands.collect { command -> currentToolbarActions.handle(command) }
                    }
                }
                Scaffold(
                    containerColor = MaterialTheme.colorScheme.background.copy(alpha = 0f),
                    floatingActionButton = {
                        if (floatingAdd) FloatingAddComputerButton(onAdd = { openAddComputer() })
                    },
                    topBar = {
                        if (native != null) return@Scaffold
                        LuminaHomeBar(
                            onShare = shareThisComputer.takeIf { hostSharingAvailable },
                            onOpenSettings = onOpenSettings,
                            compact = maxWidth < 600.dp,
                            // Invitation links ride the connection server; without one there is
                            // nothing to share, so the button stays away rather than failing.
                            onInvitation = if (!state.relayUrl.isNullOrBlank() && !state.relayDeviceId.isNullOrBlank()) {
                                { viewModel.openInvitationDialog() }
                            } else {
                                null
                            },
                            // Only when there's something to show: files, or downloads still finishing.
                            // A list that couldn't be read is not a reason to show an empty button.
                            onReceivedFiles = if (receivedFiles.isEmpty() &&
                                receivedRecovery.pendingCount == 0 &&
                                receivedRecovery.retryableCount == 0
                            ) {
                                null
                            } else {
                                { receivedFilesOpen = true }
                            },
                        )
                    },
                ) { padding ->
                    Box(
                        modifier = Modifier.fillMaxSize().padding(padding),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        // Tablets: the list beside the selected computer's details, so a wide
                        // screen shows how each computer is reached and when it was last used.
                        val twoPane =
                            desktopLayout && com.lumina.ui.platform.prefersOnScreenKeyboard && native == null && computers.isNotEmpty()
                        val selected = if (twoPane) {
                            computers.firstOrNull { it.id == selectedHostId }
                                ?: computers.firstOrNull { it.id == state.settings.lastConnectedHostId }
                                ?: computers.first()
                        } else {
                            null
                        }
                        Row(
                            Modifier.fillMaxSize().padding(horizontal = if (twoPane) 24.dp else 0.dp),
                            horizontalArrangement = Arrangement.spacedBy(32.dp, Alignment.CenterHorizontally),
                        ) {
                            OmarchyHome(
                                onEnterId = { openAddComputer(address = true) },
                                discovering = state.isDiscovering,
                                onRefresh = { viewModel.discoverHosts() },
                                loading = !state.hostsLoaded || !state.machinesLoaded,
                                // The user's own order (hosts, then saved hosts by last seen):
                                // availability flaps change a row's status, never its position.
                                hosts = computers,
                                reachability = hostReachability,
                                transportOverrides = state.transportOverrides,
                                defaultTransport = state.settings.transportPreference,
                                developerMode = state.settings.developerMode,
                                onAdd = { openAddComputer() },
                                // iOS 26 keeps Add in the system toolbar; Android phones float it.
                                addPlacement = when {
                                    native != null -> HomeAddPlacement.Toolbar
                                    floatingAdd -> HomeAddPlacement.Floating
                                    else -> HomeAddPlacement.Heading
                                },
                                onSearch = if (hasSearchableComputers) ({ showComputerSearch = true }) else null,
                                onConnect = { host -> connectFromHome(host) },
                                onOpenCompanion = { host -> connectFromHome(host, companionMode = true) },
                                onSetTransport = { host, preference -> viewModel.setSavedHostTransport(host.id, preference) },
                                onRename = { host ->
                                    renameHostId = host.id
                                    renameHostName = com.lumina.ui.text.computerDisplayName(host.displayName)
                                },
                                onRemove = { pendingDeleteHostId = it.id },
                                otherComputers = { offset, count ->
                                    // Machine rows continue the computer group as their own
                                    // keyed items, one per machine, in the saved order.
                                    items(state.vncMachines.size, key = { "vnc-${state.vncMachines[it].id}" }) { index ->
                                        val machine = state.vncMachines[index]
                                        // Per-row handlers are remembered so the rows stay
                                        // skippable when an unrelated recomposition recreates
                                        // this slot's lambdas.
                                        // Handlers typed () -> Unit: the viewmodel calls
                                        // return Job, and only the expected type coerces
                                        // the lambda body (a bare remember{} would infer
                                        // () -> Job, which is not a () -> Unit).
                                        val onConnectVnc: () -> Unit =
                                            remember(machine) { { viewModel.connectToVncMachine(machine) } }
                                        val onWakeVnc: (() -> Unit)? =
                                            remember(machine) { machine.wakeMacAddress?.let { { viewModel.wakeVncMachine(machine) } } }
                                        val onEditVnc = remember(machine.id) { { addFlow.editingVncId = machine.id } }
                                        val onRemoveVnc = remember(machine.id) { { pendingDeleteVncId = machine.id } }
                                        Box(
                                            Modifier.fillMaxWidth()
                                                .computerGroupRow(computerGroupRowPosition(offset + index, count)),
                                        ) {
                                            VncMachineRow(
                                                machine = machine,
                                                onConnect = onConnectVnc,
                                                onWake = onWakeVnc,
                                                onEdit = onEditVnc,
                                                onRemove = onRemoveVnc,
                                                desktopLayout = desktopLayout,
                                            )
                                        }
                                    }
                                    items(state.rdpMachines.size, key = { "rdp-${state.rdpMachines[it].id}" }) { index ->
                                        val machine = state.rdpMachines[index]
                                        val onConnectRdp: () -> Unit =
                                            remember(machine) { { viewModel.connectToRdpMachine(machine) } }
                                        val onWakeRdp: (() -> Unit)? =
                                            remember(machine) { machine.wakeMacAddress?.let { { viewModel.wakeRdpMachine(machine) } } }
                                        val onEditRdp = remember(machine.id) { { addFlow.editingRdpId = machine.id } }
                                        val onRemoveRdp = remember(machine.id) { { pendingDeleteRdpId = machine.id } }
                                        Box(
                                            Modifier.fillMaxWidth()
                                                .computerGroupRow(computerGroupRowPosition(offset + state.vncMachines.size + index, count)),
                                        ) {
                                            RdpMachineRow(
                                                machine = machine,
                                                onConnect = onConnectRdp,
                                                onWake = onWakeRdp,
                                                onEdit = onEditRdp,
                                                onRemove = onRemoveRdp,
                                                desktopLayout = desktopLayout,
                                            )
                                        }
                                    }
                                },
                                otherComputerCount = state.vncMachines.size + state.rdpMachines.size,
                                footer = {
                                    if (state.isAutoConnecting) {
                                        item(key = "auto-connecting") {
                                            Row(
                                                Modifier.padding(top = 20.dp, start = 4.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                            ) {
                                                LuminaLoadingIndicator(size = 20.dp)
                                                Text(
                                                    state.statusMessage.asString(),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                        }
                                    }
                                    if (recordings.isNotEmpty()) {
                                        item(key = "recordings") {
                                            RecordingsHomeEntry(
                                                recordings = recordings,
                                                onOpen = { showRecordings = true },
                                                modifier = Modifier.padding(top = 16.dp),
                                            )
                                        }
                                    }
                                },
                                desktopLayout = desktopLayout,
                                onSelect = if (twoPane) ({ host -> selectedHostId = host.id }) else null,
                                selectedHostId = selected?.id,
                                modifier = if (twoPane) {
                                    Modifier.weight(1f).widthIn(max = 600.dp)
                                } else {
                                    Modifier.widthIn(max = if (desktopLayout) 880.dp else 640.dp)
                                },
                            )
                            if (selected != null) {
                                ComputerDetailsPane(
                                    host = selected,
                                    status = hostReachability[selected.id],
                                    lastConnectedAt = state.settings.lastConnectedAt,
                                    recent = computers.filter { it.id in state.settings.lastConnectedAt }
                                        .sortedByDescending { state.settings.lastConnectedAt[it.id] }
                                        .take(4),
                                    transport = (state.transportOverrides[selected.id] ?: state.settings.transportPreference).availableIn(
                                        state.settings.developerMode,
                                    ),
                                    onConnect = { connectFromHome(selected) },
                                    onOpenCompanion = if (selected.capabilities.transport ==
                                        com.lumina.domain.model.TransportType.GLIFF
                                    ) {
                                        null
                                    } else {
                                        ({ connectFromHome(selected, companionMode = true) })
                                    },
                                    onSelect = { host -> selectedHostId = host.id },
                                    modifier = Modifier.weight(1f).widthIn(max = 600.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        if (showAndroidShareOnboarding) {
            AndroidShareOnboarding(onDismiss = { showAndroidShareOnboarding = false })
        }

        playingRecording?.let { recording ->
            SessionRecordingPlayer(
                recordingDir = recording.dir,
                title = recording.name,
                onDismiss = { playingRecording = null },
            )
        }

        SessionRecordingsSheet(
            visible = showRecordings,
            recordings = recordings,
            onPlay = { recording ->
                showRecordings = false
                playingRecording = recording
            },
            onDismiss = { showRecordings = false },
        )
    }
}

@Composable
internal fun PendingRelayInvitation(state: com.lumina.ui.viewmodel.HomeState, viewModel: HomeViewModel) {
    val l10nConnectTo = stringResource(Res.string.screens_connect_to)
    val l10nConnect = stringResource(Res.string.connect)
    state.pendingInvitation?.let { invitation ->
        LuminaExpressiveDialog(
            visible = true,
            title = l10nConnectTo.fill(invitation.deviceId),
            confirmLabel = l10nConnect,
            onConfirm = { viewModel.acceptPendingInvitation() },
            onDismiss = { viewModel.clearPendingInvitation() },
        ) {
            val connectionServer = invitation.relayUrl ?: state.relayUrl ?: stringResource(Res.string.aui_connection_server_none)
            Text(stringResource(Res.string.aui_connection_server, connectionServer))
            Text(stringResource(Res.string.ui_only_connect_if_you_recognize_this_invitation_668bae))
        }
    }
}
