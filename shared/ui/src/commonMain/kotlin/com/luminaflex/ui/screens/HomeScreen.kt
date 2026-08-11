package com.luminaflex.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import com.luminaflex.ui.components.LuminaAddRdpMachineSheet
import com.luminaflex.ui.components.LuminaAddVncMachineSheet
import com.luminaflex.ui.components.LuminaAmbientBackground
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
import com.luminaflex.ui.platform.SessionRecording
import com.luminaflex.ui.platform.TrackInteractionSurface
import com.luminaflex.ui.platform.listSessionRecordings
import com.luminaflex.ui.platform.prefersSettingsDialog
import com.luminaflex.ui.platform.rememberLuminaSafePadding
import com.luminaflex.ui.platform.requestHostOnboarding
import com.luminaflex.ui.platform.supportsHostNotificationSetting
import com.luminaflex.ui.platform.writeClipboardText
import com.luminaflex.ui.res.*
import com.luminaflex.ui.security.SetPinDialog
import com.luminaflex.ui.theme.LuminaExpressiveMotion
import com.luminaflex.ui.viewmodel.HomeViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun HomeScreen(
    onHostSelected: (String) -> Unit,
    onOpenAddressBook: () -> Unit = {},
    homeResumeToken: Int = 0,
    viewModel: HomeViewModel = koinInject(),
    previewStore: com.luminaflex.ui.preview.HostPreviewStore = koinInject(),
) {
    val state by viewModel.container.stateFlow.collectAsState()
    val hostStatuses by viewModel.hostStatuses.collectAsState()
    TrackInteractionSurface(surface = "screen.home")
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var showSetPinDialog by remember { mutableStateOf(false) }
    var relayUrlDraft by remember(state.relayUrl) { mutableStateOf(state.relayUrl.orEmpty()) }
    var renameHostId by remember { mutableStateOf<String?>(null) }
    var renameHostName by remember { mutableStateOf("") }
    var showRecordings by remember { mutableStateOf(false) }
    var playingRecording by remember { mutableStateOf<SessionRecording?>(null) }
    var recordings by remember { mutableStateOf<List<SessionRecording>>(emptyList()) }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val effectsSpec = LuminaExpressiveMotion.defaultEffectsSpec<Float>()
    val hasNoComputers =
        state.hosts.isEmpty() &&
            state.savedHosts.isEmpty() &&
            state.vncMachines.isEmpty() &&
            state.rdpMachines.isEmpty() &&
            !state.isAutoConnecting
    val useDesktopEmptyHome = prefersSettingsDialog && hasNoComputers

    DisposableEffect(viewModel) {
        onDispose(viewModel::close)
    }

    LaunchedEffect(state.relayUrl) {
        relayUrlDraft = state.relayUrl.orEmpty()
    }

    LaunchedEffect(homeResumeToken) {
        if (homeResumeToken > 0) {
            viewModel.onReturnedFromSession()
        }
    }

    // Load saved recordings on first show and refresh whenever a session ends
    // (homeResumeToken bumps on return), since a session may have produced a new capture.
    LaunchedEffect(Unit, homeResumeToken) {
        recordings = withContext(Dispatchers.Default) { listSessionRecordings() }
    }

    LaunchedEffect(viewModel) {
        viewModel.container.sideEffectFlow.collect { effect ->
            when (effect) {
                is com.luminaflex.ui.viewmodel.HomeSideEffect.NavigateToSession -> onHostSelected(effect.hostId)
                is com.luminaflex.ui.viewmodel.HomeSideEffect.CopyConfigYaml -> {
                    writeClipboardText(effect.yaml)
                    snackbarHostState.showSnackbar("Connectivity settings copied (YAML)")
                }
                is com.luminaflex.ui.viewmodel.HomeSideEffect.ShowMessage -> {
                    snackbarHostState.showSnackbar(effect.message)
                }
            }
        }
    }

    SettingsSheet(
        visible = state.settingsVisible,
        settings = state.settings,
        showHostNotificationToggle = supportsHostNotificationSetting,
        onDismiss = {
            val trimmed = relayUrlDraft.trim().trimEnd('/')
            val current = state.relayUrl.orEmpty()
            if (trimmed.isNotEmpty() && trimmed != current) {
                viewModel.configureRelayUrl(trimmed)
            }
            viewModel.closeSettings()
        },
        onAutoFindDevicesChanged = viewModel::setAutoFindDevices,
        onAutoConnectChanged = viewModel::setAutoConnectEnabled,
        onTailscaleChanged = viewModel::setTailscaleEnabled,
        onPhoneViewportChanged = viewModel::setPhoneViewportDefault,
        onHostNotificationChanged = viewModel::setHostLiveNotification,
        onThemeChanged = viewModel::setTheme,
        onAccentChanged = viewModel::setAccent,
        onStreamQualityChanged = viewModel::setStreamQualityPreset,
        onHighQualityColorChanged = viewModel::setHighQualityColor,
        onSmoothScalingChanged = viewModel::setSmoothScaling,
        onFrameRateLockChanged = viewModel::setFrameRateLock,
        onTargetFpsChanged = viewModel::setTargetFps,
        onRequirePinChanged = { enabled ->
            if (enabled && !state.settings.hasPinSet) {
                showSetPinDialog = true
            } else {
                viewModel.setRequirePin(enabled)
            }
        },
        onSetPinRequested = { showSetPinDialog = true },
        onBiometricUnlockChanged = viewModel::setBiometricUnlock,
        onAuditLoggingChanged = viewModel::setAuditLogging,
        onDeveloperModeChanged = viewModel::setDeveloperMode,
        onMenuBarIconChanged = viewModel::setMenuBarIconEnabled,
        onHideDockWhenBackgroundedChanged = viewModel::setHideDockWhenBackgrounded,
        onTurnUrlChanged = viewModel::setTurnUrl,
        onTurnUsernameChanged = viewModel::setTurnUsername,
        onTurnCredentialChanged = viewModel::setTurnCredential,
        onCollaborationChanged = viewModel::setCollaboration,
        onAiAssistChanged = viewModel::setAiAssist,
        onPrintingChanged = viewModel::setPrinting,
        onHotCornersChanged = viewModel::setHotCorners,
        onOnDisconnectActionChanged = viewModel::setOnDisconnectAction,
        onTrustLastConnectedHost = viewModel::trustLastConnectedHost,
        onRemoveTrustedHost = viewModel::removeTrustedHost,
        onRelayUrlChanged = { relayUrlDraft = it },
        onAutoReconnectSessionsChanged = viewModel::setAutoReconnectSessions,
        onTransportPreferenceChanged = viewModel::setTransportPreference,
        onExportConfigYaml = viewModel::exportSettingsYaml,
        onCodecPreferenceChanged = viewModel::setCodecPreference,
        onResolutionCapChanged = viewModel::setResolutionCap,
        onFrameRateCapChanged = viewModel::setFrameRateCap,
        onAllowCidrListChanged = viewModel::setAllowCidrList,
        onMaxSessionMinutesChanged = viewModel::setMaxSessionMinutes,
        onIdleTimeoutMinutesChanged = viewModel::setIdleTimeoutMinutes,
    )

    SetPinDialog(
        visible = showSetPinDialog,
        onDismiss = { showSetPinDialog = false },
        onConfirm = { pin ->
            viewModel.setAppPin(pin)
            showSetPinDialog = false
        },
    )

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
        visible = state.addVncMachineSheetVisible,
        onDismiss = { viewModel.closeAddVncMachineSheet() },
        onSave = { viewModel.saveVncMachine(it) },
    )

    LuminaAddRdpMachineSheet(
        visible = state.addRdpMachineSheetVisible,
        onDismiss = { viewModel.closeAddRdpMachineSheet() },
        onSave = { machine, password -> viewModel.saveRdpMachine(machine, password) },
    )

    LuminaInvitationSheet(
        visible = state.invitationDialogVisible,
        url = state.invitationUrl,
        webUrl = state.invitationWebUrl,
        isLoading = state.isGeneratingInvitation,
        onCopy = { link ->
            writeClipboardText(link)
            scope.launch { snackbarHostState.showSnackbar("Invitation link copied") }
        },
        onDismiss = { viewModel.closeInvitationDialog() },
    )

    Box(Modifier.fillMaxSize()) {
        LuminaAmbientBackground {
            Scaffold(
                modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
                containerColor = MaterialTheme.colorScheme.background.copy(alpha = 0f),
                snackbarHost = { SnackbarHost(snackbarHostState) },
                topBar = {
                    HomeTopAppBar(
                        statusMessage = if (useDesktopEmptyHome) "" else state.statusMessage,
                        onOpenAddressBook = onOpenAddressBook,
                        onOpenSettings = { viewModel.openSettings() },
                        scrollBehavior = scrollBehavior,
                    )
                },
                floatingActionButton = {
                    if (!useDesktopEmptyHome) {
                        HomeFloatingActions(
                            isDiscovering = state.isDiscovering,
                            onAddRdp = { viewModel.openAddRdpMachineSheet() },
                            onAddVnc = { viewModel.openAddVncMachineSheet() },
                            onDiscover = { viewModel.discoverHosts() },
                        )
                    }
                },
            ) { padding ->
                val safePadding = rememberLuminaSafePadding()
                BoxWithConstraints(
                    modifier =
                    Modifier
                        .fillMaxSize()
                        .padding(padding)
                        .padding(safePadding),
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

                    if (desktopLayout && useDesktopEmptyHome) {
                        DesktopEmptyHome(
                            relayEnabled = !state.relayUrl.isNullOrBlank(),
                            isDiscovering = state.isDiscovering,
                            onDiscover = { viewModel.discoverHosts() },
                            onConnectToAddress = { viewModel.connectToAddress(it) },
                            onConnectWithCode = { id, password -> viewModel.connectToRelayDevice(id, password) },
                            onShareComputer = { requestHostOnboarding() },
                            onAddWindowsPc = { viewModel.openAddRdpMachineSheet() },
                            onAddVncComputer = { viewModel.openAddVncMachineSheet() },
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
                            )

                            rdpMachineGridItems(
                                machines = state.rdpMachines,
                                previewStore = previewStore,
                                onConnect = { viewModel.connectToRdpMachine(it) },
                                onWake = { viewModel.wakeRdpMachine(it) },
                            )

                            homeSavedHostsItems(
                                isAutoConnecting = state.isAutoConnecting,
                                savedHosts = state.savedHosts,
                            ) { host ->
                                HomeSavedHostPreviewItem(
                                    host = host,
                                    previewStore = previewStore,
                                    onConnect = { viewModel.connectToHost(host.id) },
                                    onRename = {
                                        renameHostId = host.id
                                        renameHostName = host.displayName
                                    },
                                    onRemove = { viewModel.removeSavedHost(host.id) },
                                    onSetTransport = { viewModel.setSavedHostTransport(host.id, it) },
                                    online = hostStatuses[host.id],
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
                                    online = hostStatuses[host.id],
                                )
                            }

                            homeFooterConnectItems(
                                state = state,
                                onTailscale = { viewModel.enableTailscale() },
                                onManualConnect = { viewModel.connectToAddress(it) },
                                onRelayConnect = { id, password -> viewModel.connectToRelayDevice(id, password) },
                                onSupportCodeConnect = { viewModel.connectToRelayWithSupportCode(it) },
                                onRelayUrlDraftChange = { relayUrlDraft = it },
                                onApplyRelayUrl = { viewModel.configureRelayUrl(relayUrlDraft) },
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
                            )

                            rdpMachineListItems(
                                machines = state.rdpMachines,
                                previewStore = previewStore,
                                onConnect = { viewModel.connectToRdpMachine(it) },
                                onWake = { viewModel.wakeRdpMachine(it) },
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
                                        onRename = {
                                            renameHostId = host.id
                                            renameHostName = host.displayName
                                        },
                                        onRemove = { viewModel.removeSavedHost(host.id) },
                                        onSetTransport = { viewModel.setSavedHostTransport(host.id, it) },
                                        online = hostStatuses[host.id],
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
                                        online = hostStatuses[host.id],
                                    )
                                }
                            }

                            homeFooterConnectItems(
                                state = state,
                                onTailscale = { viewModel.enableTailscale() },
                                onManualConnect = { viewModel.connectToAddress(it) },
                                onRelayConnect = { id, password -> viewModel.connectToRelayDevice(id, password) },
                                onSupportCodeConnect = { viewModel.connectToRelayWithSupportCode(it) },
                                onRelayUrlDraftChange = { relayUrlDraft = it },
                                onApplyRelayUrl = { viewModel.configureRelayUrl(relayUrlDraft) },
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
            state.hosts.isEmpty()
        ) {
            OnboardingWizard(onDismiss = { viewModel.completeOnboarding() })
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
