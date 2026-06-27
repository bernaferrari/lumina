package com.luminaflex.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.ContactPage
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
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
import kotlinx.coroutines.launch
import com.luminaflex.ui.security.SetPinDialog
import com.luminaflex.ui.components.LuminaRenameHostDialog
import com.luminaflex.domain.model.Platform
import com.luminaflex.domain.model.RdpMachine
import com.luminaflex.domain.model.RemoteHost
import com.luminaflex.domain.model.VncMachine
import com.luminaflex.ui.components.LuminaAddRdpMachineSheet
import com.luminaflex.ui.components.LuminaAddVncMachineSheet
import com.luminaflex.ui.components.LuminaAmbientBackground
import com.luminaflex.ui.components.LuminaInvitationSheet
import com.luminaflex.ui.components.LuminaExpressiveSurface
import com.luminaflex.ui.components.LuminaErrorCard
import com.luminaflex.ui.components.LuminaHostPreviewCard
import com.luminaflex.ui.components.LuminaLoadingIndicator
import com.luminaflex.ui.components.LuminaContinueDeviceCard
import com.luminaflex.ui.components.homeFooterConnectItems
import com.luminaflex.ui.components.homeSavedHostsItems
import com.luminaflex.ui.components.LuminaQuickStartGuide

import com.luminaflex.ui.platform.HostModeButton
import com.luminaflex.ui.platform.homeShareLinkLabel
import com.luminaflex.ui.platform.homeViewerSubtitle
import com.luminaflex.ui.platform.rememberLuminaSafePadding
import com.luminaflex.ui.platform.requestHostOnboarding
import com.luminaflex.ui.platform.showHostProminentOnHome
import com.luminaflex.ui.platform.supportsHostMode
import com.luminaflex.ui.platform.supportsHostNotificationSetting
import androidx.compose.material3.TextButton
import com.luminaflex.ui.preview.HostPreviewStore
import com.luminaflex.ui.theme.LuminaExpressiveMotion
import com.luminaflex.ui.viewmodel.HomeState
import com.luminaflex.ui.viewmodel.HomeViewModel
import com.luminaflex.ui.viewmodel.connectivityPathLabel
import com.luminaflex.ui.viewmodel.friendlyPlatformLabel
import com.luminaflex.ui.platform.TrackInteractionSurface
import com.luminaflex.ui.platform.writeClipboardText
import org.koin.compose.koinInject

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun HomeScreen(
    onHostSelected: (String) -> Unit,
    onOpenAddressBook: () -> Unit = {},
    homeResumeToken: Int = 0,
    viewModel: HomeViewModel = koinInject(),
    previewStore: HostPreviewStore = koinInject(),
) {
    val state by viewModel.container.stateFlow.collectAsState()
    TrackInteractionSurface(surface = "screen.home")
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var showSetPinDialog by remember { mutableStateOf(false) }
    var relayUrlDraft by remember(state.relayUrl) { mutableStateOf(state.relayUrl.orEmpty()) }
    var renameHostId by remember { mutableStateOf<String?>(null) }
    var renameHostName by remember { mutableStateOf("") }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val effectsSpec = LuminaExpressiveMotion.defaultEffectsSpec<Float>()

    LaunchedEffect(state.relayUrl) {
        relayUrlDraft = state.relayUrl.orEmpty()
    }

    LaunchedEffect(homeResumeToken) {
        if (homeResumeToken > 0) {
            viewModel.onReturnedFromSession()
        }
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

    LuminaAmbientBackground {
        Scaffold(
            modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
            containerColor = MaterialTheme.colorScheme.background.copy(alpha = 0f),
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                LargeTopAppBar(
                    title = {
                        Column {
                            Text(
                                text = "Your devices",
                                style = MaterialTheme.typography.headlineLarge,
                            )
                            Text(
                                text = state.statusMessage,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    actions = {
                        IconButton(onClick = onOpenAddressBook) {
                            Icon(Icons.Rounded.ContactPage, contentDescription = "Address book")
                        }
                        IconButton(onClick = { viewModel.openSettings() }) {
                            Icon(Icons.Rounded.Settings, contentDescription = "Settings")
                        }
                    },
                    scrollBehavior = scrollBehavior,
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background.copy(alpha = 0.85f),
                        scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.95f),
                    ),
                )
            },
            floatingActionButton = {
                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    FloatingActionButton(
                        onClick = { viewModel.openAddRdpMachineSheet() },
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = "Add Windows PC")
                    }
                    FloatingActionButton(
                        onClick = { viewModel.openAddVncMachineSheet() },
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = "Add VNC computer")
                    }
                    ExtendedFloatingActionButton(
                        onClick = { viewModel.discoverHosts() },
                        icon = {
                            if (state.isDiscovering) {
                                LuminaLoadingIndicator(
                                    size = 24.dp,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            } else {
                                Icon(Icons.Rounded.Radar, contentDescription = "Find devices")
                            }
                        },
                        text = { Text(if (state.isDiscovering) "Searching…" else "Find my devices") },
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            },
        ) { padding ->
            val safePadding = rememberLuminaSafePadding()
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(safePadding),
                contentAlignment = Alignment.TopCenter,
            ) {
                val wideLayout = maxWidth >= 720.dp
                val contentMaxWidth = if (wideLayout) 840.dp else maxWidth

                if (wideLayout && state.hosts.isNotEmpty() && !state.isAutoConnecting) {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(2),
                        modifier = Modifier
                            .widthIn(max = contentMaxWidth)
                            .fillMaxHeight()
                            .padding(horizontal = 20.dp),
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
                            )
                        }

                        if (!state.isAutoConnecting && state.hosts.isNotEmpty()) {
                            item(span = { GridItemSpan(2) }) {
                                Text(
                                    text = "Nearby",
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.onBackground,
                                    modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
                                )
                            }
                        }

                        if (state.isDiscovering) {
                            item(span = { GridItemSpan(2) }) {
                                Box(
                                    modifier = Modifier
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
                        modifier = Modifier
                            .widthIn(max = contentMaxWidth)
                            .fillMaxHeight()
                            .padding(horizontal = 20.dp),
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
                                    modifier = Modifier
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
                                LuminaQuickStartGuide(
                                    onFindDevices = { viewModel.discoverHosts() },
                                    modifier = Modifier.padding(vertical = 8.dp),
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
                                )
                            }
                            item {
                                Text(
                                    text = "Nearby",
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
                                        modifier = Modifier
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
}

@Composable
private fun HostPreviewItem(
    host: RemoteHost,
    previewStore: HostPreviewStore,
    onConnect: () -> Unit,
    saved: Boolean = false,
    onRename: (() -> Unit)? = null,
    onRemove: (() -> Unit)? = null,
    onSetTransport: ((com.luminaflex.domain.model.TransportPreference) -> Unit)? = null,
) {
    LuminaHostPreviewCard(
        hostId = host.id,
        displayName = host.displayName,
        statusLine = friendlyHostStatus(host),
        pathLabel = connectivityPathLabel(host.path),
        platform = host.platform,
        previewStore = previewStore,
        onConnect = onConnect,
        onRename = onRename,
        onRemove = onRemove,
        onSetTransport = onSetTransport,
    )
}

@Composable
private fun HomeSavedHostPreviewItem(
    host: RemoteHost,
    previewStore: HostPreviewStore,
    onConnect: () -> Unit,
    onRename: () -> Unit,
    onRemove: () -> Unit,
    onSetTransport: (com.luminaflex.domain.model.TransportPreference) -> Unit,
) {
    HostPreviewItem(
        host = host,
        previewStore = previewStore,
        onConnect = onConnect,
        saved = true,
        onRename = onRename,
        onRemove = onRemove,
        onSetTransport = onSetTransport,
    )
}

private fun androidx.compose.foundation.lazy.LazyListScope.homeHeaderItems(
    state: HomeState,
    wideLayout: Boolean,
    onDiscover: () -> Unit,
    onRetry: () -> Unit,
    onDismissError: () -> Unit,
    onTailscale: () -> Unit,
    onManualConnect: (String) -> Unit,
    onRelayConnect: (String, String) -> Unit,
    onContinueLastDevice: (String) -> Unit,
    onShareInvitation: () -> Unit,
) {
    item {
        LuminaExpressiveSurface {
            HomeWelcomeHeader(
                canShareInvitation = !state.relayDeviceId.isNullOrBlank(),
                onShareInvitation = onShareInvitation,
            )
        }
    }

    if (!state.isAutoConnecting) {
        val lastId = state.settings.lastConnectedHostId
        val lastName = state.settings.lastConnectedHostName
        if (!lastId.isNullOrBlank() && !lastName.isNullOrBlank()) {
            item {
                LuminaContinueDeviceCard(
                    deviceName = lastName,
                    onContinue = { onContinueLastDevice(lastId) },
                )
            }
        }
    }

    if (state.error != null) {
        item {
            LuminaErrorCard(
                message = state.error,
                onRetry = onRetry,
                onDismiss = onDismissError,
            )
        }
    }

}

private fun androidx.compose.foundation.lazy.grid.LazyGridScope.homeHeaderItems(
    state: HomeState,
    wideLayout: Boolean,
    onDiscover: () -> Unit,
    onRetry: () -> Unit,
    onDismissError: () -> Unit,
    onTailscale: () -> Unit,
    onManualConnect: (String) -> Unit,
    onRelayConnect: (String, String) -> Unit,
    onContinueLastDevice: (String) -> Unit,
    onShareInvitation: () -> Unit,
) {
    item(span = { GridItemSpan(2) }) {
        LuminaExpressiveSurface {
            HomeWelcomeHeader(
                canShareInvitation = !state.relayDeviceId.isNullOrBlank(),
                onShareInvitation = onShareInvitation,
            )
        }
    }

    if (!state.isAutoConnecting) {
        val lastId = state.settings.lastConnectedHostId
        val lastName = state.settings.lastConnectedHostName
        if (!lastId.isNullOrBlank() && !lastName.isNullOrBlank()) {
            item(span = { GridItemSpan(2) }) {
                LuminaContinueDeviceCard(
                    deviceName = lastName,
                    onContinue = { onContinueLastDevice(lastId) },
                )
            }
        }
    }

    if (state.error != null) {
        item(span = { GridItemSpan(2) }) {
            LuminaErrorCard(
                message = state.error,
                onRetry = onRetry,
                onDismiss = onDismissError,
            )
        }
    }


}

private fun friendlyHostStatus(host: RemoteHost): String {
    val platform = friendlyPlatformLabel(host.platform)
    return if (host.online) {
        "$platform · Available now"
    } else {
        val lastSeen = formatLastSeenLabel(host.lastSeen)
        if (lastSeen != null) "$platform · Last seen $lastSeen" else platform
    }
}

private fun formatLastSeenLabel(lastSeen: String?): String? {
    if (lastSeen.isNullOrBlank()) return null
    val instant = runCatching { kotlin.time.Instant.parse(lastSeen) }.getOrNull() ?: return null
    val elapsedMs = kotlin.time.Clock.System.now().toEpochMilliseconds() - instant.toEpochMilliseconds()
    return when {
        elapsedMs < 60_000 -> "just now"
        elapsedMs < 3_600_000 -> "${elapsedMs / 60_000}m ago"
        elapsedMs < 86_400_000 -> "${elapsedMs / 3_600_000}h ago"
        elapsedMs < 604_800_000 -> "${elapsedMs / 86_400_000}d ago"
        else -> "${elapsedMs / 604_800_000}w ago"
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.vncMachineListItems(
    machines: List<VncMachine>,
    previewStore: HostPreviewStore,
    onConnect: (VncMachine) -> Unit,
    onWake: (VncMachine) -> Unit,
) {
    if (machines.isEmpty()) return
    item {
        Text(
            text = "VNC computers",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
        )
    }
    items(machines, key = { "vnc-${it.id}" }) { machine ->
        VncMachinePreviewItem(
            machine = machine,
            previewStore = previewStore,
            onConnect = { onConnect(machine) },
            onWake = machine.wakeMacAddress?.let { { onWake(machine) } },
        )
    }
}

private fun androidx.compose.foundation.lazy.grid.LazyGridScope.vncMachineGridItems(
    machines: List<VncMachine>,
    previewStore: HostPreviewStore,
    onConnect: (VncMachine) -> Unit,
    onWake: (VncMachine) -> Unit,
) {
    if (machines.isEmpty()) return
    item(span = { GridItemSpan(2) }) {
        Text(
            text = "VNC computers",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
        )
    }
    items(machines, key = { "vnc-${it.id}" }) { machine ->
        VncMachinePreviewItem(
            machine = machine,
            previewStore = previewStore,
            onConnect = { onConnect(machine) },
            onWake = machine.wakeMacAddress?.let { { onWake(machine) } },
        )
    }
}

@Composable
private fun VncMachinePreviewItem(
    machine: VncMachine,
    previewStore: HostPreviewStore,
    onConnect: () -> Unit,
    onWake: (() -> Unit)? = null,
) {
    val status = buildString {
        append("VNC · ${machine.host}:${machine.port}")
        if (machine.useTls) append(" · TLS")
        if (machine.sshTunnel != null) append(" · SSH")
    }
    LuminaHostPreviewCard(
        hostId = machine.hostEndpointId(),
        displayName = machine.name,
        statusLine = status,
        pathLabel = "Saved",
        platform = Platform.MACOS,
        previewStore = previewStore,
        onConnect = onConnect,
        onWake = onWake,
    )
}

private fun androidx.compose.foundation.lazy.LazyListScope.rdpMachineListItems(
    machines: List<RdpMachine>,
    previewStore: HostPreviewStore,
    onConnect: (RdpMachine) -> Unit,
    onWake: (RdpMachine) -> Unit,
) {
    if (machines.isEmpty()) return
    item {
        Text(
            text = "Windows PCs",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
        )
    }
    items(machines, key = { "rdp-${it.id}" }) { machine ->
        RdpMachinePreviewItem(
            machine = machine,
            previewStore = previewStore,
            onConnect = { onConnect(machine) },
            onWake = machine.wakeMacAddress?.let { { onWake(machine) } },
        )
    }
}

private fun androidx.compose.foundation.lazy.grid.LazyGridScope.rdpMachineGridItems(
    machines: List<RdpMachine>,
    previewStore: HostPreviewStore,
    onConnect: (RdpMachine) -> Unit,
    onWake: (RdpMachine) -> Unit,
) {
    if (machines.isEmpty()) return
    item(span = { GridItemSpan(2) }) {
        Text(
            text = "Windows PCs",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
        )
    }
    items(machines, key = { "rdp-${it.id}" }) { machine ->
        RdpMachinePreviewItem(
            machine = machine,
            previewStore = previewStore,
            onConnect = { onConnect(machine) },
            onWake = machine.wakeMacAddress?.let { { onWake(machine) } },
        )
    }
}

@Composable
private fun RdpMachinePreviewItem(
    machine: RdpMachine,
    previewStore: HostPreviewStore,
    onConnect: () -> Unit,
    onWake: (() -> Unit)? = null,
) {
    val status = buildString {
        append("RDP · ${machine.host}:${machine.port}")
        if (!machine.domain.isNullOrBlank()) append(" · ${machine.domain}")
    }
    LuminaHostPreviewCard(
        hostId = machine.hostEndpointId(),
        displayName = machine.name,
        statusLine = status,
        pathLabel = "Saved",
        platform = Platform.WINDOWS,
        previewStore = previewStore,
        onConnect = onConnect,
        onWake = onWake,
    )
}

@Composable
private fun HomeWelcomeHeader(
    canShareInvitation: Boolean = false,
    onShareInvitation: () -> Unit = {},
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (showHostProminentOnHome && supportsHostMode) {
            Text(
                text = "Share this computer",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = "Let someone else connect securely — we'll walk you through relay and trust.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            HostModeButton(modifier = Modifier.padding(top = 8.dp))
            if (canShareInvitation) {
                TextButton(
                    onClick = onShareInvitation,
                    modifier = Modifier.padding(top = 2.dp),
                ) {
                    Text("Share invitation link")
                }
            }
        } else {
            Text(
                text = "Connect to your computers",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = homeViewerSubtitle(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (supportsHostMode && !showHostProminentOnHome) {
                TextButton(
                    onClick = { requestHostOnboarding() },
                    modifier = Modifier.padding(top = 4.dp),
                ) {
                    Text(homeShareLinkLabel())
                }
            }
            if (canShareInvitation) {
                TextButton(
                    onClick = onShareInvitation,
                    modifier = Modifier.padding(top = 2.dp),
                ) {
                    Text("Share invitation link")
                }
            }
        }
    }
}