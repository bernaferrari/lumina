package com.luminaflex.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.RdpMachine
import com.luminaflex.domain.model.RemoteHost
import com.luminaflex.domain.model.VncMachine
import com.luminaflex.ui.components.LuminaAddRdpMachineSheet
import com.luminaflex.ui.components.LuminaAddVncMachineSheet
import com.luminaflex.ui.components.LuminaAmbientBackground
import com.luminaflex.ui.components.LuminaExpressiveDialog
import com.luminaflex.ui.components.LuminaInvitationSheet
import com.luminaflex.ui.components.LuminaLoadingIndicator
import com.luminaflex.ui.components.LuminaQuickStartGuide
import com.luminaflex.ui.components.LuminaRenameHostDialog
import com.luminaflex.ui.components.NoDevicesFoundIllustration
import com.luminaflex.ui.components.home.DesktopEmptyHome
import com.luminaflex.ui.components.home.HomeFloatingActions
import com.luminaflex.ui.components.home.HomeSavedHostPreviewItem
import com.luminaflex.ui.components.home.HomeTopAppBar
import com.luminaflex.ui.components.home.HostPreviewItem
import com.luminaflex.ui.components.home.OmarchyHome
import com.luminaflex.ui.components.home.OmarchySetupSheet
import com.luminaflex.ui.components.home.homeHeaderItems
import com.luminaflex.ui.components.home.rdpMachineGridItems
import com.luminaflex.ui.components.home.rdpMachineListItems
import com.luminaflex.ui.components.home.vncMachineGridItems
import com.luminaflex.ui.components.home.vncMachineListItems
import com.luminaflex.ui.components.homeFooterConnectItems
import com.luminaflex.ui.components.homeSavedHostsItems
import com.luminaflex.ui.components.session.RecordingsHomeEntry
import com.luminaflex.ui.components.session.SessionRecordingPlayer
import com.luminaflex.ui.components.session.SessionRecordingsSheet
import com.luminaflex.ui.platform.HostModeButton
import com.luminaflex.ui.platform.SessionRecording
import com.luminaflex.ui.platform.TrackInteractionSurface
import com.luminaflex.ui.platform.listSessionRecordings
import com.luminaflex.ui.platform.prefersSettingsDialog
import com.luminaflex.ui.platform.requestHostOnboarding
import com.luminaflex.ui.platform.writeClipboardText
import com.luminaflex.ui.res.*
import com.luminaflex.ui.theme.LuminaExpressiveMotion
import com.luminaflex.ui.viewmodel.HomeViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource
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
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val effectsSpec = LuminaExpressiveMotion.defaultEffectsSpec<Float>()
    val hasNoComputers =
        state.hosts.isEmpty() &&
            state.savedHosts.isEmpty() &&
            state.vncMachines.isEmpty() &&
            state.rdpMachines.isEmpty() &&
            !state.isAutoConnecting
    val useDesktopEmptyHome = prefersSettingsDialog && hasNoComputers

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
                showOmarchySetup = false
                viewModel.dismissPairing()
            },
            onVnc = {
                viewModel.completeOnboarding()
                showOmarchySetup = false
                viewModel.dismissPairing()
                viewModel.openAddVncMachineSheet()
            },
            onRdp = {
                viewModel.completeOnboarding()
                showOmarchySetup = false
                viewModel.dismissPairing()
                viewModel.openAddRdpMachineSheet()
            },
        )
    }

    Box(Modifier.fillMaxSize()) {
        LuminaAmbientBackground {
            Scaffold(
                modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
                containerColor = MaterialTheme.colorScheme.background.copy(alpha = 0f),
                topBar = {
                    HomeTopAppBar(
                        statusMessage = if (useDesktopEmptyHome) "" else state.statusMessage,
                        onOpenAddressBook = onOpenAddressBook,
                        onOpenSettings = onOpenSettings,
                        scrollBehavior = scrollBehavior,
                    )
                },
                floatingActionButton = {
                    if (prefersSettingsDialog && !useDesktopEmptyHome) {
                        HomeFloatingActions(onAddComputer = { showOmarchySetup = true })
                    }
                },
            ) { padding ->
                BoxWithConstraints(
                    modifier =
                    Modifier
                        .fillMaxSize()
                        .padding(padding),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    val wideLayout = maxWidth >= 720.dp
                    val desktopLayout = prefersSettingsDialog && maxWidth >= 900.dp
                    val contentMaxWidth =
                        when {
                            desktopLayout -> 1080.dp
                            wideLayout -> 840.dp
                            else -> 560.dp
                        }
                    val horizontalContentPadding = if (desktopLayout) 32.dp else 20.dp

                    if (!prefersSettingsDialog) {
                        OmarchyHome(
                            hosts = (state.hosts + state.savedHosts).distinctBy { it.id }.sortedByDescending { it.online },
                            discovering = state.isDiscovering,
                            reachability = hostReachability,
                            error = state.error,
                            onAdd = { showOmarchySetup = true },
                            onDiscover = { viewModel.discoverHosts() },
                            onConnect = { host -> viewModel.connectToHost(host.id) },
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
                                homeFooterConnectItems(
                                    state = state,
                                    onTailscale = { viewModel.enableTailscale() },
                                    onManualConnect = { viewModel.connectToAddress(it) },
                                    onRelayConnect = { id, password -> viewModel.connectToRelayDevice(id, password) },
                                    onSupportCodeConnect = { viewModel.connectToRelayWithSupportCode(it) },
                                )
                            },
                            modifier = Modifier.widthIn(max = 600.dp),
                        )
                    } else if (useDesktopEmptyHome) {
                        DesktopEmptyHome(
                            discovering = state.isDiscovering,
                            statusMessage = state.statusMessage,
                            error = state.error,
                            onAddComputer = { showOmarchySetup = true },
                            onShareComputer = { requestHostOnboarding() },
                            modifier =
                            Modifier
                                .fillMaxSize()
                                .padding(horizontal = horizontalContentPadding, vertical = 20.dp),
                        )
                    } else if (wideLayout && state.hosts.isNotEmpty() && !state.isAutoConnecting) {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(2),
                            modifier =
                            Modifier
                                .widthIn(max = contentMaxWidth)
                                .fillMaxHeight()
                                .padding(horizontal = horizontalContentPadding),
                            contentPadding = PaddingValues(bottom = 112.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            homeHeaderItems(
                                state = state,
                                wideLayout = true,
                                onDiscover = { viewModel.discoverHosts() },
                                onRetry = { viewModel.discoverHosts() },
                                onDismissError = { viewModel.clearError() },
                                onTailscale = { viewModel.enableTailscale() },
                                onManualConnect = { viewModel.connectToAddress(it) },
                                onRelayConnect = { id, password -> viewModel.connectToRelayDevice(id, password) },
                                onContinueLastDevice = { viewModel.connectToHost(it) },
                                onShareInvitation = { viewModel.openInvitationDialog() },
                            )
                            if (recordings.isNotEmpty()) {
                                item(span = { GridItemSpan(2) }) {
                                    RecordingsHomeEntry(
                                        recordings = recordings,
                                        onOpen = { showRecordings = true },
                                    )
                                }
                            }

                            vncMachineGridItems(
                                machines = state.vncMachines,
                                previewStore = previewStore,
                                onConnect = { viewModel.connectToVncMachine(it) },
                                onWake = { viewModel.wakeVncMachine(it) },
                                onEdit = { editingVnc = it },
                                onRemove = { pendingDeleteVnc = it },
                            )

                            rdpMachineGridItems(
                                machines = state.rdpMachines,
                                previewStore = previewStore,
                                onConnect = { viewModel.connectToRdpMachine(it) },
                                onWake = { viewModel.wakeRdpMachine(it) },
                                onEdit = { editingRdp = it },
                                onRemove = { pendingDeleteRdp = it },
                            )

                            homeSavedHostsItems(
                                isAutoConnecting = state.isAutoConnecting,
                                savedHosts = state.savedHosts,
                            ) { host ->
                                HomeSavedHostPreviewItem(
                                    host = host,
                                    previewStore = previewStore,
                                    onConnect = { viewModel.connectToHost(host.id) },
                                    onOpenCompanion = { viewModel.connectToHost(host.id, companionMode = true) },
                                    onRename = {
                                        renameHostId = host.id
                                        renameHostName = host.displayName
                                    },
                                    onRemove = { pendingDeleteHost = host },
                                    onSetTransport = { viewModel.setSavedHostTransport(host.id, it) },
                                    reachability = hostReachability[host.id],
                                )
                            }

                            if (!state.isAutoConnecting && state.hosts.isNotEmpty()) {
                                item(span = { GridItemSpan(2) }) {
                                    Text(
                                        text = stringResource(Res.string.home_nearby),
                                        style = MaterialTheme.typography.titleLarge,
                                        color = MaterialTheme.colorScheme.onBackground,
                                        modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
                                    )
                                }
                            }

                            if (state.isDiscovering) {
                                item(span = { GridItemSpan(2) }) {
                                    Box(
                                        modifier =
                                        Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 8.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        LuminaLoadingIndicator(
                                            size = 40.dp,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                }
                            }

                            items(state.hosts, key = { it.id }) { host ->
                                HostPreviewItem(
                                    host = host,
                                    previewStore = previewStore,
                                    onConnect = { viewModel.connectToHost(host.id) },
                                    onOpenCompanion = { viewModel.connectToHost(host.id, companionMode = true) },
                                    reachability = hostReachability[host.id],
                                )
                            }

                            homeFooterConnectItems(
                                state = state,
                                onTailscale = { viewModel.enableTailscale() },
                                onManualConnect = { viewModel.connectToAddress(it) },
                                onRelayConnect = { id, password -> viewModel.connectToRelayDevice(id, password) },
                                onSupportCodeConnect = { viewModel.connectToRelayWithSupportCode(it) },
                            )
                        }
                    } else {
                        LazyColumn(
                            modifier =
                            Modifier
                                .widthIn(max = contentMaxWidth)
                                .fillMaxHeight()
                                .padding(horizontal = horizontalContentPadding),
                            contentPadding = PaddingValues(bottom = 112.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            homeHeaderItems(
                                state = state,
                                wideLayout = false,
                                onDiscover = { viewModel.discoverHosts() },
                                onRetry = { viewModel.discoverHosts() },
                                onDismissError = { viewModel.clearError() },
                                onTailscale = { viewModel.enableTailscale() },
                                onManualConnect = { viewModel.connectToAddress(it) },
                                onRelayConnect = { id, password -> viewModel.connectToRelayDevice(id, password) },
                                onContinueLastDevice = { viewModel.connectToHost(it) },
                                onShareInvitation = { viewModel.openInvitationDialog() },
                            )
                            if (recordings.isNotEmpty()) {
                                item {
                                    RecordingsHomeEntry(
                                        recordings = recordings,
                                        onOpen = { showRecordings = true },
                                    )
                                }
                            }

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

                            if (state.isAutoConnecting) {
                                item {
                                    Box(
                                        modifier =
                                        Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 24.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                            LuminaLoadingIndicator(
                                                size = 48.dp,
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                            Text(
                                                text = state.statusMessage,
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.padding(top = 12.dp),
                                            )
                                        }
                                    }
                                }
                            } else if (
                                state.hosts.isEmpty() &&
                                state.savedHosts.isEmpty() &&
                                !state.isDiscovering
                            ) {
                                item {
                                    Column(
                                        modifier =
                                        Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 8.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                    ) {
                                        NoDevicesFoundIllustration()
                                        Spacer(modifier = Modifier.height(12.dp))
                                        Text(
                                            text = stringResource(Res.string.home_no_devices),
                                            style = MaterialTheme.typography.titleMedium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                        Text(
                                            text = stringResource(Res.string.home_no_devices_desc),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            textAlign = TextAlign.Center,
                                        )
                                    }
                                }
                                item {
                                    LuminaQuickStartGuide(
                                        onFindDevices = { viewModel.discoverHosts() },
                                    )
                                }
                            } else {
                                homeSavedHostsItems(
                                    isAutoConnecting = state.isAutoConnecting,
                                    savedHosts = state.savedHosts,
                                    forceOfflineDisplay = true,
                                ) { host ->
                                    HomeSavedHostPreviewItem(
                                        host = host,
                                        previewStore = previewStore,
                                        onConnect = { viewModel.connectToHost(host.id) },
                                        onOpenCompanion = { viewModel.connectToHost(host.id, companionMode = true) },
                                        onRename = {
                                            renameHostId = host.id
                                            renameHostName = host.displayName
                                        },
                                        onRemove = { pendingDeleteHost = host },
                                        onSetTransport = { viewModel.setSavedHostTransport(host.id, it) },
                                        reachability = hostReachability[host.id],
                                    )
                                }
                                item {
                                    Text(
                                        text = stringResource(Res.string.home_nearby),
                                        style = MaterialTheme.typography.titleLarge,
                                        color = MaterialTheme.colorScheme.onBackground,
                                        modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
                                    )
                                }

                                item {
                                    AnimatedVisibility(
                                        visible = state.isDiscovering,
                                        enter = fadeIn(effectsSpec),
                                        exit = fadeOut(effectsSpec),
                                    ) {
                                        Box(
                                            modifier =
                                            Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 8.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            LuminaLoadingIndicator(
                                                size = 40.dp,
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                        }
                                    }
                                }

                                items(state.hosts, key = { it.id }) { host ->
                                    HostPreviewItem(
                                        host = host,
                                        previewStore = previewStore,
                                        onConnect = { viewModel.connectToHost(host.id) },
                                        onOpenCompanion = { viewModel.connectToHost(host.id, companionMode = true) },
                                        reachability = hostReachability[host.id],
                                    )
                                }
                            }

                            homeFooterConnectItems(
                                state = state,
                                onTailscale = { viewModel.enableTailscale() },
                                onManualConnect = { viewModel.connectToAddress(it) },
                                onRelayConnect = { id, password -> viewModel.connectToRelayDevice(id, password) },
                                onSupportCodeConnect = { viewModel.connectToRelayWithSupportCode(it) },
                            )
                        }
                    }
                }
            }
        }

        // First-run onboarding wizard — only after config has hydrated (so returning
        // users don't see a flash), never completed, and with no hosts yet saved.
        if (state.configHydrated &&
            !state.settings.onboardingCompleted &&
            state.savedHosts.isEmpty() &&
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
