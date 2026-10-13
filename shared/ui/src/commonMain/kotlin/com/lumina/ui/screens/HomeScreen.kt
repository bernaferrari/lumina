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
import com.lumina.ui.components.LuminaAddRdpMachineSheet
import com.lumina.ui.components.LuminaAddVncMachineSheet
import com.lumina.ui.components.LuminaExpressiveDialog
import com.lumina.ui.components.LuminaInvitationSheet
import com.lumina.ui.components.LuminaLoadingIndicator
import com.lumina.ui.components.LuminaOmarchyBackdrop
import com.lumina.ui.components.LuminaRenameHostDialog
import com.lumina.ui.components.home.ComputerSearchDialog
import com.lumina.ui.components.home.ComputerSearchEntry
import com.lumina.ui.components.home.FloatingAddComputerButton
import com.lumina.ui.components.home.HomeAddPlacement
import com.lumina.ui.components.home.LauncherKind
import com.lumina.ui.components.home.LuminaHomeBar
import com.lumina.ui.components.home.OmarchyHome
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.components.home.OmarchySetupSheet
import com.lumina.ui.components.home.RdpMachineRow
import com.lumina.ui.components.home.VncMachineRow
import com.lumina.ui.components.home.computerGroupRow
import com.lumina.ui.components.home.computerGroupRowPosition
import com.lumina.ui.components.home.computerSearchDetail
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
import com.lumina.ui.platform.shareThisDeviceLabel
import com.lumina.ui.platform.showReceivedFiles
import com.lumina.ui.platform.writeClipboardText
import com.lumina.ui.res.*
import com.lumina.ui.theme.isAutomaticAppearance
import com.lumina.ui.theme.omarchyWebsiteThemes
import com.lumina.ui.viewmodel.HomeViewModel
import com.lumina.ui.viewmodel.homeComputers
import com.lumina.ui.viewmodel.isTailnetCandidate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject

@Composable
private fun AndroidShareOnboarding(onDismiss: () -> Unit) {
    val localizedShareThisDevice = stringResource(Res.string.ui_share_this_device_c0377b)

    LuminaExpressiveDialog(
        visible = true,
        onDismiss = onDismiss,
        title = localizedShareThisDevice,
        confirmLabel = "Done",
        onConfirm = onDismiss,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(Res.string.ui_grant_screen_capture_and_remote_control_acces_96fa00))
            HostModeButton(modifier = Modifier.fillMaxWidth())
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun HomeScreen(
    onOpenSettings: () -> Unit = {},
    homeResumeToken: Int = 0,
    onShowMessage: suspend (String) -> Unit = {},
    viewModel: HomeViewModel = koinInject(),
    previewStore: com.lumina.ui.preview.HostPreviewStore = koinInject(),
    receivedFilesHistory: ReceivedFilesHistory = koinInject(),
) {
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
                            onShowMessage("Couldn’t open received files. Check your file manager and try again.")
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
    var editingVncId by rememberSaveable { mutableStateOf<String?>(null) }
    var editingRdpId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDeleteVncId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDeleteRdpId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDeleteHostId by rememberSaveable { mutableStateOf<String?>(null) }
    var showRecordings by rememberSaveable { mutableStateOf(false) }
    var playingRecording by remember { mutableStateOf<SessionRecording?>(null) }
    var recordings by remember { mutableStateOf<List<SessionRecording>>(emptyList()) }
    var showAndroidShareOnboarding by rememberSaveable { mutableStateOf(false) }
    var showOmarchySetup by rememberSaveable { mutableStateOf(false) }
    var showComputerSearch by rememberSaveable { mutableStateOf(false) }
    var searchSeed by rememberSaveable { mutableStateOf("") }
    var startWithNearby by rememberSaveable { mutableStateOf(false) }
    var startWithServices by rememberSaveable { mutableStateOf(false) }
    var startWithAddress by rememberSaveable { mutableStateOf(false) }
    // The candidate prefill for the address page: set when a tailnet candidate
    // row routes into explicit address entry, cleared with the other start flags.
    var setupInitialAddress by rememberSaveable { mutableStateOf("") }
    var setupInitialName by rememberSaveable { mutableStateOf("") }
    // Edited and pending entities are kept as ids and re-resolved from state, so the
    // dialogs survive recomposition without saving the objects themselves.
    val editingVnc = editingVncId?.let { id -> state.vncMachines.firstOrNull { it.id == id } }
    val editingRdp = editingRdpId?.let { id -> state.rdpMachines.firstOrNull { it.id == id } }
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
        startWithNearby = nearby
        startWithServices = services
        startWithAddress = address
        setupInitialAddress = initialAddress
        setupInitialName = initialName
        showOmarchySetup = true
    }

    // Keep the code and its error in context until the server accepts it. This also
    // clears saved dialog visibility when returning from the resulting session.
    LaunchedEffect(state.supportCodeLaunchRevision) {
        if (state.supportCodeLaunchRevision > 0) showOmarchySetup = false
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

    LaunchedEffect(homeResumeToken) {
        if (homeResumeToken > 0) {
            viewModel.onReturnedFromSession()
        }
    }

    LaunchedEffect(state.settings.autoFindDevices, homeResumeToken) {
        if (state.settings.autoFindDevices) {
            while (true) {
                delay(30_000)
                viewModel.discoverHosts(showErrors = false)
            }
        }
    }

    // Load saved recordings on first show and refresh whenever a session ends
    // (homeResumeToken bumps on return), since a session may have produced a new capture.
    LaunchedEffect(Unit, homeResumeToken) {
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

    LuminaAddVncMachineSheet(
        visible = state.addVncMachineSheetVisible || editingVnc != null,
        onDismiss = {
            editingVncId = null
            viewModel.closeAddVncMachineSheet()
        },
        onSave = {
            editingVncId = null
            viewModel.saveVncMachine(it)
        },
        existing = editingVnc,
        onBack = if (editingVnc == null) {
            {
                viewModel.closeAddVncMachineSheet()
                openAddComputer(services = true)
            }
        } else {
            null
        },
    )

    LuminaAddRdpMachineSheet(
        visible = state.addRdpMachineSheetVisible || editingRdp != null,
        onDismiss = {
            editingRdpId = null
            viewModel.closeAddRdpMachineSheet()
        },
        onSave = { machine, password ->
            editingRdpId = null
            viewModel.saveRdpMachine(machine, password)
        },
        existing = editingRdp,
        onBack = if (editingRdp == null) {
            {
                viewModel.closeAddRdpMachineSheet()
                openAddComputer(services = true)
            }
        } else {
            null
        },
    )

    pendingDeleteVnc?.let { machine ->
        LuminaExpressiveDialog(
            visible = true,
            onDismiss = { pendingDeleteVncId = null },
            title = "Remove ${machine.name}?",
            confirmLabel = "Remove",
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
            title = "Remove ${machine.name}?",
            confirmLabel = "Remove",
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
            title = "Remove ${host.displayName}?",
            confirmLabel = "Remove",
            destructive = true,
            onConfirm = {
                viewModel.removeSavedHost(host.id)
                pendingDeleteHostId = null
            },
        ) {
            Text(stringResource(Res.string.ui_this_removes_the_computer_and_its_stored_cred_5946b7))
        }
    }

    state.pendingInvitation?.let { invitation ->
        LuminaExpressiveDialog(
            visible = true,
            title = "Connect to ${invitation.deviceId}?",
            confirmLabel = "Connect",
            onConfirm = { viewModel.acceptPendingInvitation() },
            onDismiss = { viewModel.clearPendingInvitation() },
        ) {
            Text("Connection server: ${invitation.relayUrl ?: state.relayUrl ?: "none"}")
            Text(stringResource(Res.string.ui_only_connect_if_you_recognize_this_invitation_668bae))
        }
    }

    LuminaInvitationSheet(
        visible = state.invitationDialogVisible,
        url = state.invitationUrl,
        webUrl = state.invitationWebUrl,
        isLoading = state.isGeneratingInvitation,
        onCopy = { link ->
            writeClipboardText(link)
            scope.launch {
                onShowMessage(
                    if (link.startsWith("Lumina ID") ||
                        link.first().isDigit()
                    ) {
                        "Copied"
                    } else {
                        "Invitation link copied"
                    },
                )
            }
        },
        onDismiss = { viewModel.closeInvitationDialog() },
        deviceId = state.relayDeviceId,
        password = state.relayDevicePassword,
    )

    if (showOmarchySetup || state.pairingPreview != null) {
        OmarchySetupSheet(
            startWithNearby = startWithNearby,
            startWithServices = startWithServices,
            startWithAddress = startWithAddress,
            preview = state.pairingPreview,
            initialAddress = setupInitialAddress,
            initialName = setupInitialName,
            error = state.pairingError,
            busy = state.pairingBusy,
            supportCodeBusy = state.supportCodeBusy,
            supportCodeError = state.supportCodeError,
            relayEnabled = !state.relayUrl.isNullOrBlank(),
            nearbyHosts = state.nearbyHosts,
            discovering = state.isDiscovering,
            discoveryError = state.discoveryError,
            onSelectHost = { hostId ->
                showOmarchySetup = false
                viewModel.connectToHost(hostId)
            },
            onDiscover = { viewModel.discoverHosts(localOnly = true) },
            onAddress = { address ->
                showOmarchySetup = false
                viewModel.connectToAddress(address)
            },
            onCode = { id, password ->
                showOmarchySetup = false
                viewModel.connectToRelayDevice(id, password)
            },
            onSupportCode = { code ->
                viewModel.connectToRelayWithSupportCode(code)
            },
            onPreview = { viewModel.previewPairing(it) },
            onConfirm = {
                showOmarchySetup = false
                viewModel.confirmPairing()
            },
            onDismiss = {
                viewModel.completeOnboarding()
                startWithNearby = false
                startWithServices = false
                startWithAddress = false
                setupInitialAddress = ""
                setupInitialName = ""
                showOmarchySetup = false
                viewModel.dismissPairing()
                viewModel.clearSupportCodeFeedback()
            },
            onVnc = {
                viewModel.completeOnboarding()
                startWithNearby = false
                startWithServices = false
                startWithAddress = false
                setupInitialAddress = ""
                setupInitialName = ""
                showOmarchySetup = false
                viewModel.dismissPairing()
                viewModel.openAddVncMachineSheet()
            },
            onRdp = {
                viewModel.completeOnboarding()
                startWithNearby = false
                startWithServices = false
                startWithAddress = false
                setupInitialAddress = ""
                setupInitialName = ""
                showOmarchySetup = false
                viewModel.dismissPairing()
                viewModel.openAddRdpMachineSheet()
            },
        )
    }

    if (showComputerSearch) {
        val entries = computers.map { host ->
            ComputerSearchEntry(
                "lumina:${host.id}",
                host.displayName,
                host.computerSearchDetail(),
                onConnect = { connectFromHome(host) },
            )
        } + state.vncMachines.map { machine ->
            ComputerSearchEntry(
                "vnc:${machine.id}",
                machine.name,
                "VNC · ${machine.host}:${machine.port}",
                onConnect = { viewModel.connectToVncMachine(machine) },
            )
        } + state.rdpMachines.map { machine ->
            ComputerSearchEntry(
                "rdp:${machine.id}",
                machine.name,
                "RDP · ${machine.host}:${machine.port}",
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
            { showComputerSearch = true },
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
                    LaunchedEffect(native) {
                        native.homeCommands.collect { command ->
                            when (command) {
                                com.lumina.ui.navigation.HomeToolbarCommand.ADD -> openAddComputer()
                                com.lumina.ui.navigation.HomeToolbarCommand.SETTINGS -> onOpenSettings()
                                com.lumina.ui.navigation.HomeToolbarCommand.RECEIVED_FILES -> receivedFilesOpen = true
                                com.lumina.ui.navigation.HomeToolbarCommand.INVITATION -> viewModel.openInvitationDialog()
                            }
                        }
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
                        OmarchyHome(
                            onEnterId = { openAddComputer(address = true) },
                            discovering = state.isDiscovering,
                            // The user's own order (hosts, then saved hosts by last seen):
                            // availability flaps change a row's status, never its position.
                            hosts = computers,
                            reachability = hostReachability,
                            transportOverrides = state.transportOverrides,
                            defaultTransport = state.settings.transportPreference,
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
                                renameHostName = host.displayName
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
                                    val onEditVnc = remember(machine.id) { { editingVncId = machine.id } }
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
                                    val onEditRdp = remember(machine.id) { { editingRdpId = machine.id } }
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
                                                state.statusMessage,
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
                            modifier = Modifier.widthIn(max = if (desktopLayout) 880.dp else 640.dp),
                        )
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

/** What the launcher can do besides connecting: the home screen's own actions. */
private fun homeLauncherActions(onAdd: () -> Unit, onShare: (() -> Unit)?, onSettings: () -> Unit): List<ComputerSearchEntry> =
    listOfNotNull(
        ComputerSearchEntry(
            "action:add",
            "Add computer",
            "Nearby, by address, or set one up",
            LauncherKind.Action,
            OmarchyHomeIcons.Add,
            onConnect = onAdd,
        ),
        onShare?.let { share ->
            ComputerSearchEntry(
                "action:share",
                shareThisDeviceLabel(),
                "Let another device connect here",
                LauncherKind.Action,
                OmarchyHomeIcons.Upload,
                onConnect = share,
            )
        },
        ComputerSearchEntry(
            "action:settings",
            "Settings",
            "Appearance, connections, picture and privacy",
            LauncherKind.Action,
            OmarchyHomeIcons.Settings,
            onConnect = onSettings,
        ),
    )

/** Every Omarchy theme, plus Automatic; choosing one applies it at once, like `omarchy-theme-set`. */
private fun homeLauncherThemes(accent: String, mode: String, apply: (accent: String, mode: String) -> Unit): List<ComputerSearchEntry> =
    listOf(
        ComputerSearchEntry(
            "theme:automatic",
            "Automatic",
            "Theme that follows this computer",
            LauncherKind.Theme,
            OmarchyHomeIcons.Theme,
            current = isAutomaticAppearance(accent, mode),
        ) { apply("omarchy", "system") },
    ) + omarchyWebsiteThemes.map { theme ->
        ComputerSearchEntry(
            "theme:${theme.id}",
            theme.name,
            if (theme.dark) "Dark theme" else "Light theme",
            LauncherKind.Theme,
            swatch = theme,
            current = accent == "omarchy:${theme.id}" && !isAutomaticAppearance(accent, mode),
        ) { apply("omarchy:${theme.id}", if (theme.dark) "dark" else "light") }
    }
