package com.luminaflex.ui.screens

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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.RdpMachine
import com.luminaflex.domain.model.RemoteHost
import com.luminaflex.domain.model.VncMachine
import com.luminaflex.ui.components.LuminaAddRdpMachineSheet
import com.luminaflex.ui.components.LuminaAddVncMachineSheet
import com.luminaflex.ui.components.LuminaOmarchyBackdrop
import com.luminaflex.ui.components.LuminaExpressiveDialog
import com.luminaflex.ui.components.LuminaInvitationSheet
import com.luminaflex.ui.components.LuminaLoadingIndicator
import com.luminaflex.ui.components.LuminaRenameHostDialog
import com.luminaflex.ui.components.home.ComputerSearchDialog
import com.luminaflex.ui.components.home.ComputerSearchEntry
import com.luminaflex.ui.components.home.HomeTopAppBar
import com.luminaflex.ui.components.home.OmarchyDesktopHeader
import com.luminaflex.ui.components.home.OmarchyHome
import com.luminaflex.ui.components.home.OmarchySetupSheet
import com.luminaflex.ui.components.home.RdpMachineRow
import com.luminaflex.ui.components.home.VncMachineRow
import com.luminaflex.ui.components.home.computerSearchDetail
import com.luminaflex.ui.components.home.rdpMachineListItems
import com.luminaflex.ui.components.home.vncMachineListItems
import com.luminaflex.ui.components.session.RecordingsHomeEntry
import com.luminaflex.ui.components.session.SessionRecordingPlayer
import com.luminaflex.ui.components.session.SessionRecordingsSheet
import com.luminaflex.ui.platform.HostModeButton
import com.luminaflex.ui.platform.SessionRecording
import com.luminaflex.ui.platform.TrackInteractionSurface
import com.luminaflex.ui.platform.listSessionRecordings
import com.luminaflex.ui.platform.requestHostOnboarding
import com.luminaflex.ui.platform.writeClipboardText
import com.luminaflex.ui.res.*
import com.luminaflex.ui.viewmodel.HomeViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

@Composable
private fun AndroidShareOnboarding(onDismiss: () -> Unit) {
    LuminaExpressiveDialog(
        visible = true,
        onDismiss = onDismiss,
        title = "Share this device",
        confirmLabel = "Done",
        onConfirm = onDismiss,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Grant screen capture and remote-control access, then start sharing.")
            HostModeButton(modifier = Modifier.fillMaxWidth())
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun HomeScreen(
    onOpenAddressBook: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    homeResumeToken: Int = 0,
    onShowMessage: suspend (String) -> Unit = {},
    viewModel: HomeViewModel = koinInject(),
    previewStore: com.luminaflex.ui.preview.HostPreviewStore = koinInject(),
) {
    val state by viewModel.container.stateFlow.collectAsState()
    val hasSearchableComputers = (state.hosts + state.savedHosts).distinctBy { it.id }.isNotEmpty() ||
        state.vncMachines.isNotEmpty() || state.rdpMachines.isNotEmpty()
    val hostReachability by viewModel.hostReachability.collectAsState()
    TrackInteractionSurface(surface = "screen.home")
    val scope = rememberCoroutineScope()
    var renameHostId by remember { mutableStateOf<String?>(null) }
    var renameHostName by remember { mutableStateOf("") }
    var editingVnc by remember { mutableStateOf<VncMachine?>(null) }
    var editingRdp by remember { mutableStateOf<RdpMachine?>(null) }
    var pendingDeleteVnc by remember { mutableStateOf<VncMachine?>(null) }
    var pendingDeleteRdp by remember { mutableStateOf<RdpMachine?>(null) }
    var pendingDeleteHost by remember { mutableStateOf<RemoteHost?>(null) }
    var showRecordings by remember { mutableStateOf(false) }
    var playingRecording by remember { mutableStateOf<SessionRecording?>(null) }
    var recordings by remember { mutableStateOf<List<SessionRecording>>(emptyList()) }
    var showAndroidShareOnboarding by remember { mutableStateOf(false) }
    var showOmarchySetup by remember { mutableStateOf(false) }
    var showComputerSearch by remember { mutableStateOf(false) }
    var startWithNearby by remember { mutableStateOf(false) }
    var startWithServices by remember { mutableStateOf(false) }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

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
            editingVnc = null
            viewModel.closeAddVncMachineSheet()
        },
        onSave = {
            editingVnc = null
            viewModel.saveVncMachine(it)
        },
        existing = editingVnc,
        onBack = if (editingVnc == null) {
            {
                viewModel.closeAddVncMachineSheet()
                startWithNearby = false
                startWithServices = true
                showOmarchySetup = true
            }
        } else {
            null
        },
    )

    LuminaAddRdpMachineSheet(
        visible = state.addRdpMachineSheetVisible || editingRdp != null,
        onDismiss = {
            editingRdp = null
            viewModel.closeAddRdpMachineSheet()
        },
        onSave = { machine, password ->
            editingRdp = null
            viewModel.saveRdpMachine(machine, password)
        },
        existing = editingRdp,
        onBack = if (editingRdp == null) {
            {
                viewModel.closeAddRdpMachineSheet()
                startWithNearby = false
                startWithServices = true
                showOmarchySetup = true
            }
        } else {
            null
        },
    )

    pendingDeleteVnc?.let { machine ->
        LuminaExpressiveDialog(
            visible = true,
            onDismiss = { pendingDeleteVnc = null },
            title = "Remove ${machine.name}?",
            confirmLabel = "Remove",
            onConfirm = {
                viewModel.deleteVncMachine(machine)
                pendingDeleteVnc = null
            },
        ) {
            Text("This removes the saved VNC connection and its stored credentials.")
        }
    }

    pendingDeleteRdp?.let { machine ->
        LuminaExpressiveDialog(
            visible = true,
            onDismiss = { pendingDeleteRdp = null },
            title = "Remove ${machine.name}?",
            confirmLabel = "Remove",
            onConfirm = {
                viewModel.deleteRdpMachine(machine)
                pendingDeleteRdp = null
            },
        ) {
            Text("This removes the saved RDP connection and its stored credentials.")
        }
    }

    pendingDeleteHost?.let { host ->
        LuminaExpressiveDialog(
            visible = true,
            onDismiss = { pendingDeleteHost = null },
            title = "Remove ${host.displayName}?",
            confirmLabel = "Remove",
            onConfirm = {
                viewModel.removeSavedHost(host.id)
                pendingDeleteHost = null
            },
        ) {
            Text("This removes the computer and its stored credentials from this device.")
        }
    }

    LuminaInvitationSheet(
        visible = state.invitationDialogVisible,
        url = state.invitationUrl,
        webUrl = state.invitationWebUrl,
        isLoading = state.isGeneratingInvitation,
        onCopy = { link ->
            writeClipboardText(link)
            scope.launch { onShowMessage("Invitation link copied") }
        },
        onDismiss = { viewModel.closeInvitationDialog() },
    )

    if (showOmarchySetup || state.pairingPreview != null) {
        OmarchySetupSheet(
            startWithNearby = startWithNearby,
            startWithServices = startWithServices,
            preview = state.pairingPreview,
            error = state.pairingError,
            busy = state.pairingBusy,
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
                showOmarchySetup = false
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
                showOmarchySetup = false
                viewModel.dismissPairing()
            },
            onVnc = {
                viewModel.completeOnboarding()
                startWithNearby = false
                startWithServices = false
                showOmarchySetup = false
                viewModel.dismissPairing()
                viewModel.openAddVncMachineSheet()
            },
            onRdp = {
                viewModel.completeOnboarding()
                startWithNearby = false
                startWithServices = false
                showOmarchySetup = false
                viewModel.dismissPairing()
                viewModel.openAddRdpMachineSheet()
            },
        )
    }

    if (showComputerSearch) {
        val entries = (state.hosts + state.savedHosts).distinctBy { it.id }.map { host ->
            ComputerSearchEntry(
                "lumina:${host.id}",
                host.displayName,
                host.computerSearchDetail(),
                onConnect = { viewModel.connectToHost(host.id) },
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
        }
        ComputerSearchDialog(entries, onDismiss = { showComputerSearch = false }, onAdd = {
            startWithServices = false
            startWithNearby = false
            showOmarchySetup = true
        })
    }

    Box(Modifier.fillMaxSize()) {
        LuminaOmarchyBackdrop {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val desktopLayout = maxWidth >= 1000.dp
                Scaffold(
                    modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
                    containerColor = MaterialTheme.colorScheme.background.copy(alpha = 0f),
                    topBar = {
                        if (desktopLayout) {
                            OmarchyDesktopHeader(
                                onShare = {
                                    if (!requestHostOnboarding()) showAndroidShareOnboarding = true
                                },
                                onOpenAddressBook = onOpenAddressBook,
                                onOpenSettings = onOpenSettings,
                            )
                        } else {
                            HomeTopAppBar(
                                statusMessage = "",
                                onSearch = if (hasSearchableComputers) ({ showComputerSearch = true }) else null,
                                onOpenAddressBook = onOpenAddressBook,
                                onOpenSettings = onOpenSettings,
                                scrollBehavior = scrollBehavior,
                            )
                        }
                    },
                ) { padding ->
                    Box(
                        modifier = Modifier.fillMaxSize().padding(padding),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        OmarchyHome(
                            hosts = (state.hosts + state.savedHosts).distinctBy { it.id }.sortedByDescending { it.online },
                            discovering = state.isDiscovering,
                            reachability = hostReachability,
                            transportOverrides = state.transportOverrides,
                            defaultTransport = state.settings.transportPreference,
                            error = state.error,
                            onAdd = {
                                startWithServices = false
                                startWithNearby = false
                                showOmarchySetup = true
                            },
                            onDiscover = {
                                startWithServices = false
                                startWithNearby = true
                                showOmarchySetup = true
                                viewModel.discoverHosts(localOnly = true)
                            },
                            onSearch = if (hasSearchableComputers) ({ showComputerSearch = true }) else null,
                            onConnect = { host -> viewModel.connectToHost(host.id) },
                            onOpenCompanion = { host -> viewModel.connectToHost(host.id, companionMode = true) },
                            onSetTransport = { host, preference -> viewModel.setSavedHostTransport(host.id, preference) },
                            onDismissError = { viewModel.clearError() },
                            onRename = { host ->
                                renameHostId = host.id
                                renameHostName = host.displayName
                            },
                            onRemove = { pendingDeleteHost = it },
                            otherComputers = {
                                if (recordings.isNotEmpty()) {
                                    item { RecordingsHomeEntry(recordings = recordings, onOpen = { showRecordings = true }) }
                                }
                                if (state.isAutoConnecting) {
                                    item {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        ) {
                                            LuminaLoadingIndicator(size = 24.dp)
                                            Text(state.statusMessage, style = MaterialTheme.typography.bodyMedium)
                                        }
                                    }
                                }
                                if (!desktopLayout) {
                                    vncMachineListItems(
                                        machines = state.vncMachines,
                                        previewStore = previewStore,
                                        onConnect = { viewModel.connectToVncMachine(it) },
                                        onWake = { viewModel.wakeVncMachine(it) },
                                        onEdit = { editingVnc = it },
                                        onRemove = { pendingDeleteVnc = it },
                                    )
                                    rdpMachineListItems(
                                        machines = state.rdpMachines,
                                        previewStore = previewStore,
                                        onConnect = { viewModel.connectToRdpMachine(it) },
                                        onWake = { viewModel.wakeRdpMachine(it) },
                                        onEdit = { editingRdp = it },
                                        onRemove = { pendingDeleteRdp = it },
                                    )
                                }
                            },
                            desktopOtherComputers = {
                                state.vncMachines.forEachIndexed { index, machine ->
                                    if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.58f))
                                    VncMachineRow(
                                        machine = machine,
                                        onConnect = { viewModel.connectToVncMachine(machine) },
                                        onWake = machine.wakeMacAddress?.let { { viewModel.wakeVncMachine(machine) } },
                                        onEdit = { editingVnc = machine },
                                        onRemove = { pendingDeleteVnc = machine },
                                        desktopLayout = true,
                                        groupedDesktopRow = true,
                                    )
                                }
                                if (state.vncMachines.isNotEmpty() && state.rdpMachines.isNotEmpty()) {
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.58f))
                                }
                                state.rdpMachines.forEachIndexed { index, machine ->
                                    if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.58f))
                                    RdpMachineRow(
                                        machine = machine,
                                        onConnect = { viewModel.connectToRdpMachine(machine) },
                                        onWake = machine.wakeMacAddress?.let { { viewModel.wakeRdpMachine(machine) } },
                                        onEdit = { editingRdp = machine },
                                        onRemove = { pendingDeleteRdp = machine },
                                        desktopLayout = true,
                                        groupedDesktopRow = true,
                                    )
                                }
                            },
                            hasOtherComputers = state.vncMachines.isNotEmpty() || state.rdpMachines.isNotEmpty(),
                            onShare = {
                                if (!requestHostOnboarding()) showAndroidShareOnboarding = true
                            },
                            desktopLayout = desktopLayout,
                            // The desktop list has 40dp internal gutters on each side.
                            // 880dp outer width produces the reference's 800dp content column.
                            modifier = Modifier.widthIn(max = if (desktopLayout) 880.dp else 840.dp),
                        )
                    }
                }
            }
        }

        // First-run onboarding wizard — only after config has hydrated (so returning
        // users don't see a flash), never completed, and with no hosts yet saved.
        if (state.configHydrated &&
            !state.settings.onboardingCompleted &&
            state.savedHosts.isEmpty() &&
            state.hosts.isEmpty() &&
            state.vncMachines.isEmpty() &&
            state.rdpMachines.isEmpty() &&
            state.pairingPreview == null &&
            !state.pairingBusy &&
            !showOmarchySetup
        ) {
            OnboardingWizard(
                onDismiss = { viewModel.completeOnboarding() },
                onConnectToComputer = {
                    viewModel.completeOnboarding()
                    showOmarchySetup = true
                },
                onShareComputer = {
                    viewModel.completeOnboarding()
                    if (!requestHostOnboarding()) showAndroidShareOnboarding = true
                },
            )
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
