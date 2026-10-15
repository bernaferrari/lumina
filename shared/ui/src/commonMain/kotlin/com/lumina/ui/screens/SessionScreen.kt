package com.lumina.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.HotCornerAction
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.security.SessionPermissionPolicy
import com.lumina.domain.security.allowsInput
import com.lumina.engine.sunshine.SunshineStreamState
import com.lumina.ui.components.HotCornerOverlay
import com.lumina.ui.components.LuminaAmbientBackground
import com.lumina.ui.components.LuminaDisplayPickerSheet
import com.lumina.ui.components.LuminaRemoteFinderSheet
import com.lumina.ui.components.LuminaRemoteKeyboardSheet
import com.lumina.ui.components.LuminaTouchBarSheet
import com.lumina.ui.components.WhiteboardOverlay
import com.lumina.ui.components.session.NativeDeckVideo
import com.lumina.ui.components.session.SessionAuthDialogs
import com.lumina.ui.components.session.SessionBottomBar
import com.lumina.ui.components.session.SessionChatSheet
import com.lumina.ui.components.session.SessionConnectionPresentation
import com.lumina.ui.components.session.SessionConnectionStage
import com.lumina.ui.components.session.SessionControlDeck
import com.lumina.ui.components.session.SessionErrorOverlay
import com.lumina.ui.components.session.SessionFileTransferTray
import com.lumina.ui.components.session.SessionFloatingToolbar
import com.lumina.ui.components.session.SessionPerformanceOverlay
import com.lumina.ui.components.session.SessionPermissionDialog
import com.lumina.ui.components.session.SessionQueueIndicator
import com.lumina.ui.components.session.SessionTopOverlay
import com.lumina.ui.components.session.SessionTunnelSheet
import com.lumina.ui.components.session.SessionVideoRegion
import com.lumina.ui.components.session.resolveHostTheme
import com.lumina.ui.components.session.resolveSessionAppearance
import com.lumina.ui.components.session.sessionControlUnavailableReason
import com.lumina.ui.components.session.sessionDiagnosticReportFor
import com.lumina.ui.platform.CompanionSystemBars
import com.lumina.ui.platform.FILE_PICKER_UNAVAILABLE
import com.lumina.ui.platform.FILE_STAGING_FAILED
import com.lumina.ui.platform.ObserveSessionPictureInPicture
import com.lumina.ui.platform.TrackInteractionSurface
import com.lumina.ui.platform.canExportReceivedFolder
import com.lumina.ui.platform.luminaSafeDrawingPadding
import com.lumina.ui.platform.nativeVideoRequiresPresentationSurface
import com.lumina.ui.platform.prefersOnScreenKeyboard
import com.lumina.ui.platform.rememberFilePickerLauncher
import com.lumina.ui.platform.rememberFolderPickerLauncher
import com.lumina.ui.platform.rememberImagePickerLauncher
import com.lumina.ui.platform.rememberSessionFileDropModifier
import com.lumina.ui.platform.rememberSessionWindowHost
import com.lumina.ui.res.*
import com.lumina.ui.security.ObserveSessionStreamBackground
import com.lumina.ui.theme.LuminaExpressiveMotion
import com.lumina.ui.viewmodel.SessionViewModel
import com.lumina.ui.viewmodel.connectivityPathLabel
import com.lumina.ui.viewmodel.session.SessionLaunchCredential
import com.lumina.ui.viewmodel.session.VideoHealth
import com.lumina.ui.viewmodel.session.validUndo
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject

/**
 * Session screen — composition root. Assembles the video region, top status
 * cluster, bottom control bar, and connection-failed overlay from the focused
 * composables in [com.lumina.ui.components.session]. All rendering, gesture
 * routing, toolbar, sheets, and dialog logic live in those component files.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SessionScreen(
    hostId: String,
    companionMode: Boolean = false,
    launchCredential: SessionLaunchCredential? = null,
    onLaunchCredentialConsumed: () -> Unit = {},
    exitRequested: Boolean = false,
    onExitRequestHandled: () -> Unit = {},
    onDisconnect: () -> Unit,
    overHome: Boolean = false,
    onConnected: () -> Unit = {},
    viewModel: SessionViewModel = koinInject(),
) {
    val state by viewModel.container.stateFlow.collectAsState()
    val performanceComparison by viewModel.performanceComparison.state.collectAsState()
    val iconLoader = remember(viewModel, state.hostId, state.connectionStatus, state.companionSnapshot?.generation) {
        viewModel.companionIconLoader()
    }
    val sunshineUiState = remember(viewModel.sunshineStreamController) {
        // The screen renders phase and dimensions, not the per-frame counter.
        viewModel.sunshineStreamController.state.map { it.copy(decodedFrames = 0) }.distinctUntilChanged()
    }
    val sunshineState by sunshineUiState.collectAsState(initial = SunshineStreamState())
    // Presentation mapping (kept minimal): only Interrupted renders the
    // "Video interrupted" card + Retry. Unavailable defers to the existing
    // honest connection/video-off/FAILED states; Live, IdleButHealthy and
    // Starting-within-grace render nothing extra (an unchanged desktop is
    // normal, not an alarm).
    val videoHealth by viewModel.videoHealth.collectAsState()
    val videoStalled = videoHealth == VideoHealth.Interrupted
    val diagnosticReport = remember(state, sunshineState) {
        sessionDiagnosticReportFor(state, sunshineState)
    }
    val diagnosticRetry: () -> Unit = {
        when {
            state.sunshineErrorMessage != null && state.sunshineIdentityAvailable -> {
                viewModel.startSunshineStream()
            }
            state.sunshineErrorMessage != null -> {
                viewModel.probeSunshine()
            }
            else -> {
                viewModel.retryConnect()
            }
        }
    }
    ObserveSessionStreamBackground(
        onBackground = { viewModel.onSessionBackground() },
        onForeground = { viewModel.onSessionForeground() },
    )
    val configRepository: ConfigRepository = koinInject()
    val config by configRepository.observeConfig().collectAsState(initial = LuminaConfig())
    TrackInteractionSurface(
        surface = "screen.session",
        attrs = mapOf("host_id" to hostId),
    )
    if (state.keyboardSheetVisible) {
        TrackInteractionSurface(surface = "sheet.remote_keyboard")
    }
    if (state.touchBarSheetVisible) {
        TrackInteractionSurface(surface = "sheet.touch_bar")
    }
    if (state.finderVisible) {
        TrackInteractionSurface(surface = "sheet.remote_finder")
    }
    if (state.viewportPresetBarVisible) {
        TrackInteractionSurface(surface = "bar.viewport_presets")
    }
    val windowHost = rememberSessionWindowHost()
    val snackbarHostState = remember { SnackbarHostState() }
    val snackbarScope = rememberCoroutineScope()
    val effectsSpec = LuminaExpressiveMotion.defaultEffectsSpec<Float>()
    val pickFile =
        rememberFilePickerLauncher { path ->
            when {
                path == FILE_PICKER_UNAVAILABLE -> viewModel.notifyFilePickerUnavailable()
                path == FILE_STAGING_FAILED -> viewModel.notifyFileStagingFailed()
                path.isNotBlank() -> viewModel.uploadFile(path)
            }
        }
    val pickFileForFinder = rememberFilePickerLauncher(selection = viewModel::beginFileUploadSelection) { selected, path ->
        when {
            path == FILE_PICKER_UNAVAILABLE -> viewModel.notifyFilePickerUnavailable()
            path == FILE_STAGING_FAILED -> viewModel.notifyFileStagingFailed()
            path.isNotBlank() -> viewModel.uploadSelectedFile(selected, path)
        }
    }
    var folderSelection by remember(viewModel) {
        mutableStateOf<com.lumina.ui.viewmodel.session.SessionFinderController.FolderUploadSelection?>(null)
    }
    val pickFolderForFinder = rememberFolderPickerLauncher { path ->
        val selected = folderSelection
        folderSelection = null
        if (path != null && selected != null) viewModel.uploadSelectedFolder(selected, path)
    }
    val chooseFolderForFinder: () -> Unit = {
        viewModel.beginFolderUploadSelection()?.let { selected ->
            folderSelection = selected
            pickFolderForFinder()
        }
    }
    val pickImage =
        rememberImagePickerLauncher { path ->
            when {
                path == FILE_STAGING_FAILED -> viewModel.notifyFileStagingFailed()
                path.isNotBlank() -> viewModel.uploadFile(path)
            }
        }

    ObserveSessionPictureInPicture(
        active = state.connectionStatus == ConnectionStatus.CONNECTED,
    )

    DisposableEffect(hostId) {
        onDispose(viewModel::close)
    }

    LaunchedEffect(state.viewportPreset) {
        windowHost.applyPreset(state.viewportPreset)
    }

    DisposableEffect(Unit) {
        onDispose { windowHost.resetToDefault() }
    }

    val fileDropEnabled =
        state.connectionStatus == ConnectionStatus.CONNECTED &&
            config.features.fileDragDrop &&
            !state.watchOnlyMode
    val sessionFileDropModifier =
        rememberSessionFileDropModifier(fileDropEnabled) { paths ->
            paths.forEach { path -> viewModel.uploadFile(path) }
        }

    LuminaRemoteKeyboardSheet(
        visible = state.keyboardSheetVisible,
        onDismiss = { viewModel.closeKeyboardSheet() },
        onSendText = { text, mode -> viewModel.sendRemoteText(text, mode) },
        onReadClipboard = {
            when (
                val content =
                    com.lumina.ui.platform
                        .readClipboardContent()
            ) {
                is com.lumina.ui.platform.ClipboardContent.Text -> content.value
                else -> null
            }
        },
        onSendSpecialKey = { key -> viewModel.sendRemoteSpecialKey(key) },
    )

    LuminaTouchBarSheet(
        visible = state.touchBarSheetVisible,
        onDismiss = { viewModel.closeTouchBarSheet() },
        onSendSpecialKey = { key -> viewModel.sendRemoteSpecialKey(key) },
    )

    SessionAuthDialogs(state = state, viewModel = viewModel)
    SessionPermissionDialog(
        pending = state.pendingPermissionRequest,
        onAllowOnce = { viewModel.respondToPermissionRequest(granted = true, always = false) },
        onAllowAlways = { viewModel.respondToPermissionRequest(granted = true, always = true) },
        onDeny = { viewModel.respondToPermissionRequest(granted = false, always = false) },
    )

    LuminaRemoteFinderSheet(
        visible = state.finderVisible,
        loading = state.finderLoading,
        listing = state.finderListing,
        onDismiss = { viewModel.closeRemoteFinder() },
        onRefresh = { viewModel.refreshRemoteFinder() },
        onNavigateUp = { viewModel.remoteFinderNavigateUp() },
        onOpenPath = { viewModel.openRemoteFinderPath(it) },
        onDownloadFile = { viewModel.downloadRemoteFinderFile(it) },
        onUploadHere = pickFileForFinder,
        folderTransferSupported = remember { canExportReceivedFolder() },
        onDownloadFolder = { viewModel.downloadRemoteFinderFolder(it) },
        onUploadFolder = chooseFolderForFinder,
    )

    LuminaDisplayPickerSheet(
        visible = state.displayPickerVisible,
        displays = state.displays,
        selectedIndex = state.selectedDisplayIndex,
        onDismiss = { viewModel.dismissDisplayPicker() },
        onSelect = { viewModel.selectDisplay(it) },
    )

    SessionChatSheet(
        visible = state.chatVisible,
        messages = state.chatMessages,
        onSend = { viewModel.sendChatMessage(it) },
        onDismiss = { viewModel.toggleChat() },
    )

    SessionTunnelSheet(
        visible = state.tunnelSheetVisible,
        tunnels = state.tunnels,
        onOpen = { viewModel.openTunnel(it) },
        onClose = { viewModel.closeTunnel(it) },
        onDismiss = { viewModel.toggleTunnelSheet() },
    )

    LaunchedEffect(hostId) {
        val updateLease = com.lumina.ui.platform.acquireUpdateSession()
        if (updateLease == null) {
            snackbarHostState.showSnackbar("Finish the update in Lumina before connecting.")
            onDisconnect()
            return@LaunchedEffect
        }
        try {
            viewModel.connect(hostId = hostId, companionMode = companionMode, launchCredential = launchCredential)
            onLaunchCredentialConsumed()
            kotlinx.coroutines.awaitCancellation()
        } finally {
            updateLease.close()
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.container.sideEffectFlow.collect { effect ->
            when (effect) {
                is com.lumina.ui.viewmodel.SessionSideEffect.Disconnected -> onDisconnect()
                is com.lumina.ui.viewmodel.SessionSideEffect.ShowToast -> {
                    // Show on a child coroutine so the collector keeps draining
                    // side effects while the snackbar is on screen; a pending
                    // snackbar is dismissed first so the newest message wins.
                    snackbarScope.launch {
                        snackbarHostState.currentSnackbarData?.dismiss()
                        snackbarHostState.showSnackbar(effect.message)
                    }
                }
            }
        }
    }

    LaunchedEffect(exitRequested) {
        if (exitRequested) {
            onExitRequestHandled()
            viewModel.disconnect()
        }
    }

    val density = LocalDensity.current
    var headerHeight by remember { mutableStateOf(80.dp) }
    var controlsHeight by remember { mutableStateOf(88.dp) }
    val sessionTitle = state.hostDisplayName.ifBlank { hostId }
    val pathLabel = state.connectionPath?.let { connectivityPathLabel(it) }

    // One theme authority (RVW-U): the preference resolves once and every surface
    // consumes the result — system bars, host-themed chrome, and the control deck.
    // The deck's appearance (N10) additionally falls back to the viewer's own
    // MaterialTheme scheme when there is no host theme to match, never a fixed palette.
    val resolvedHostTheme = resolveHostTheme(state.companionSnapshot?.theme, config.app.matchHostTheme)
    val sessionColorScheme = resolveSessionAppearance(state.companionSnapshot?.theme, config.app.matchHostTheme, MaterialTheme.colorScheme)
    if (state.companionMode || state.nativeVideoSession) {
        CompanionSystemBars(
            background = sessionColorScheme.background,
            darkIcons = sessionColorScheme.background.luminance() > 0.5f,
        )
    }

    val connected = state.connectionStatus == ConnectionStatus.CONNECTED
    val sharedDeck = state.companionMode || state.nativeVideoSession
    val nativePictureSize by remember(viewModel) {
        viewModel.frameFlow.map { it?.let { frame -> frame.width to frame.height } }.distinctUntilChanged()
    }.collectAsState(initial = null)
    var settingsOpen by remember(hostId) { mutableStateOf(false) }
    var comparisonOpen by remember(hostId) { mutableStateOf(false) }
    var transfersOpen by remember(hostId) { mutableStateOf(false) }
    var performanceGraphsVisible by remember(hostId) { mutableStateOf(false) }
    var windowsPinned by remember(hostId) { mutableStateOf(false) }
    var windowsDocking by remember(hostId) { mutableStateOf(false) }
    LaunchedEffect(hostId, state.nativeVideoSession, state.viewportPreset, nativePictureSize, windowsPinned, windowsDocking) {
        if (state.nativeVideoSession && state.viewportPreset.isFull && !windowsPinned && !windowsDocking) {
            nativePictureSize?.let { (width, height) -> windowHost.fitVideo(width, height) }
        }
    }
    val nativeDeckVideo = if (state.nativeVideoSession) {
        NativeDeckVideo(
            enabled = state.nativeVideoEnabled,
            changing = state.nativeVideoChanging,
            live = nativePictureSize != null && connected,
            connected = connected,
            error = state.nativeVideoError,
            width = nativePictureSize?.first ?: 1280,
            height = nativePictureSize?.second ?: 720,
            touchMode = state.pointerMode == com.lumina.domain.model.RemotePointerMode.ABSOLUTE,
            audioSupported = state.audioSupported,
            audioEnabled = state.audioEnabled,
            onEnabledChange = viewModel::setDesktopVideoEnabled,
            onTouchModeChange = { touch ->
                if (touch != (state.pointerMode == com.lumina.domain.model.RemotePointerMode.ABSOLUTE)) viewModel.togglePointerMode()
            },
            onFit = {
                viewModel.resetViewportTransform()
                if (!windowsPinned && !windowsDocking) nativePictureSize?.let { (width, height) -> windowHost.fitVideo(width, height) }
            },
            onToggleAudio = viewModel::toggleAudio,
            surface = { onPhysicalKeyDown ->
                SessionVideoRegion(state, viewModel, Modifier.fillMaxSize(), onPhysicalKeyDown)
            },
            zoom = state.viewportZoom,
            panX = state.viewportPanX,
            panY = state.viewportPanY,
        )
    } else {
        null
    }
    // The session's authenticated connection can carry literal input (MSG_INPUT on the
    // control stream) whenever it is connected and input is permitted — with or
    // without any video stream. This is the video-free companion input route.
    val sessionInputAvailable = connected && !state.sunshineOnly && !state.watchOnlyMode && state.permissions.allowsInput()
    SessionConnectionPresentation(
        title = sessionTitle,
        pathLabel = pathLabel,
        status = state.connectionStatus,
        errorMessage = state.errorMessage,
        overHome = overHome,
        awaitingAuthentication = state.pendingVncAuth != null || state.pendingRdpAuth != null || state.pendingCertTrust != null,
        // Sunshine and surface-dependent native decoders need their output view mounted.
        // Desktop native and bridge decoders can establish a picture while Home remains visible.
        awaitFirstPicture = !state.companionMode && !state.sunshineOnly && (!state.nativeVideoSession || state.nativeVideoEnabled),
        pictureRequiresPresentationSurface = state.nativeVideoSession && nativeVideoRequiresPresentationSurface,
        // Retry/disconnect clear frameFlow. Check its current value too, so an older Compose
        // size observation cannot establish a replacement connection after that clear.
        pictureAvailable = nativePictureSize != null && viewModel.frameFlow.value != null,
        pictureError = state.nativeVideoError ?: if (videoStalled) "Couldn’t receive the computer’s screen. Try again." else null,
        onCancel = { viewModel.disconnect() },
        onRetry = { viewModel.retryConnect() },
        onReady = onConnected,
        access = state.accessAsk,
        onAsk = if (viewModel.canAskToConnect || state.accessAsk != null) ({ viewModel.askToConnect() }) else null,
        onCancelAsk = { viewModel.cancelAskToConnect() },
    )
    if (overHome) return

    val performanceOverlay: (@Composable (Modifier) -> Unit)? = if (performanceGraphsVisible) {
        { modifier ->
            SessionPerformanceOverlay(
                metrics = viewModel.metricsFlow,
                hostPerformance = state.companionSnapshot?.streamPerformance,
                connected = connected,
                onClose = { performanceGraphsVisible = false },
                modifier = modifier,
            )
        }
    } else {
        null
    }

    // Local completed files and interruption history outlive the remote connection.
    val fileTransferTray: @Composable (Modifier) -> Unit = { modifier ->
        SessionFileTransferTray(
            state = state,
            expanded = transfersOpen,
            onExpandedChange = { transfersOpen = it },
            onCancel = { viewModel.cancelFileTransfer(it) },
            onRetryUpload = pickFile,
            onRetryDownload = { viewModel.openRemoteFinder() },
            onDismissTransfer = { viewModel.dismissFileTransfer(it) },
            onRetrySavingDownloads = { viewModel.retrySavingDownloads() },
            folderSaveSupported = remember { canExportReceivedFolder() },
            onExportReceivedFile = if (remember { com.lumina.ui.platform.canExportReceivedFile() || canExportReceivedFolder() }) {
                { viewModel.exportReceivedFile(it) }
            } else {
                null
            },
            onShowReceivedFiles = if (remember { com.lumina.ui.platform.canRevealReceivedFiles() }) {
                { viewModel.showReceivedFiles() }
            } else {
                null
            },
            modifier = modifier,
        )
    }

    HostThemed(resolvedHostTheme) {
        LuminaAmbientBackground {
            Scaffold(
                snackbarHost = { SnackbarHost(snackbarHostState) },
                containerColor = if (sharedDeck) sessionColorScheme.background else MaterialTheme.colorScheme.background,
            ) { padding ->
                HotCornerOverlay(
                    enabled = config.features.hotCorners,
                    onAction = { action ->
                        when (action) {
                            HotCornerAction.TOGGLE_TOOLBAR -> viewModel.toggleToolbar()
                            HotCornerAction.TOGGLE_WATCH_ONLY -> viewModel.toggleWatchOnlyMode()
                            HotCornerAction.DISCONNECT -> viewModel.disconnect()
                        }
                    },
                ) {
                    Box(
                        modifier =
                        Modifier
                            .fillMaxSize()
                            .padding(padding)
                            .then(sessionFileDropModifier),
                    ) {
                        val desktopViewport = Modifier.fillMaxSize().padding(
                            top = headerHeight,
                            bottom = controlsHeight,
                        )
                        if (!sharedDeck) {
                            if (state.connectionStatus == ConnectionStatus.CONNECTED) {
                                SessionVideoRegion(
                                    state = state,
                                    viewModel = viewModel,
                                    modifier = desktopViewport,
                                )
                            } else if (state.connectionStatus != ConnectionStatus.ERROR) {
                                SessionConnectionStage(
                                    status = state.connectionStatus,
                                    awaitingAuthentication =
                                    state.pendingVncAuth != null || state.pendingRdpAuth != null || state.pendingCertTrust != null,
                                    onCancel = { viewModel.disconnect() },
                                    modifier = Modifier.fillMaxSize().padding(top = 80.dp),
                                )
                            }
                        }

                        SessionControlDeck(
                            windowsPinned = windowsPinned,
                            onWindowsPinnedChange = {
                                if (windowsPinned != it) windowsDocking = true
                                windowsPinned = it
                            },
                            onWindowsDockingTransitionChange = { windowsDocking = it },
                            onOpenSettings = { settingsOpen = true },
                            performanceGraphsVisible = performanceGraphsVisible,
                            onPerformanceGraphsChange = { performanceGraphsVisible = it },
                            performanceOverlay = performanceOverlay,
                            visible = state.companionDeckVisible || state.nativeVideoSession,
                            videoStalled = videoStalled,
                            videoOnly = state.sunshineOnly,
                            fullScreen = sharedDeck,
                            nativeVideo = nativeDeckVideo,
                            hostName = sessionTitle,
                            favorites = state.companionFavorites,
                            deckLayout = state.companionDeckLayout,
                            onToggleFavorite = { viewModel.toggleCompanionFavorite(it) },
                            onMoveFavorite = { key, delta -> viewModel.moveCompanionFavorite(key, delta) },
                            onDeckLayoutChange = { viewModel.setCompanionDeckLayout(it) },
                            snapshot = state.companionSnapshot,
                            loading = state.companionLoading,
                            errorMessage = state.companionErrorMessage,
                            sessionColorScheme = sessionColorScheme,
                            watchOnly = state.watchOnlyMode,
                            hostId = state.hostId,
                            onRefresh = { viewModel.refreshDesktopCompanion() },
                            onReconnect = { viewModel.retryConnect() },
                            onDisconnect = { viewModel.disconnect() },
                            onDismiss = { if (sharedDeck) viewModel.disconnect() else viewModel.closeCompanionDeck() },
                            onInvokeAction = { viewModel.invokeDesktopAction(it) },
                            onLoadIcons = iconLoader,
                            onPreview = { viewModel.requestCompanionPreview() },
                            preview = state.companionPreview,
                            previewLoading = state.companionPreviewLoading,
                            previewError = state.companionPreviewError,
                            sunshineController = viewModel.sunshineStreamController,
                            sunshineState = sunshineState,
                            sunshineVideoEnabled = state.sunshineVideoEnabled,
                            sunshineIdentityAvailable = state.sunshineIdentityAvailable,
                            sunshinePairing = state.sunshinePairing,
                            sunshinePairingPin = state.sunshinePairingPin,
                            sunshineHost = state.resolvedEndpoint,
                            sunshineError = state.sunshineErrorMessage,
                            sessionInputAvailable = sessionInputAvailable,
                            onSessionInput = { viewModel.sendLiteralInput(it) },
                            textSubmissions = state.companionTextSubmissions,
                            onSubmitText = { target, text, onDecided -> viewModel.submitSessionText(target, text, onDecided) },
                            onRetryText = { target, opId, onDecided -> viewModel.retrySessionText(target, opId, onDecided) },
                            onDismissText = { target, opId -> viewModel.dismissSessionText(target, opId) },
                            onSendToCurrentText = { target, opId, onDecided ->
                                viewModel.sendSessionTextToCurrentFocus(target, opId, onDecided)
                            },
                            inputInterruption = state.literalInputInterruption,
                            onDismissInputInterruption = { viewModel.dismissLiteralInputInterruption() },
                            onSunshineVideoEnabledChange = { viewModel.setSunshineVideoEnabled(it) },
                            onProbeSunshine = { viewModel.probeSunshine() },
                            onBeginSunshinePairing = { viewModel.beginSunshinePairing() },
                            onCancelSunshinePairing = { viewModel.cancelSunshinePairing() },
                            onStartSunshine = { viewModel.startSunshineStream() },
                            onStopSunshine = { viewModel.stopSunshineStream() },
                            onScreenshot = { copy ->
                                if (state.nativeVideoSession) viewModel.takeScreenshot(copy) else viewModel.takeSunshineScreenshot(copy)
                            },
                            screenshotBusy = state.screenshotBusy,
                            sessionStatusOverlay = if (sharedDeck) {
                                { fileTransferTray(Modifier) }
                            } else {
                                null
                            },
                            onSendImage = pickImage,
                            onSendFile = pickFile,
                            onBrowseRemoteFiles = { viewModel.openRemoteFinder() },
                            onShowFileTransfers = { transfersOpen = true },
                            fileTransferCount = state.fileTransfers.size,
                            fileTransferEnabled = state.connectionStatus == ConnectionStatus.CONNECTED &&
                                SessionPermissionPolicy.checkFileTransfer(
                                    state.permissions,
                                ) is com.lumina.domain.security.PermissionDecision.Allow,
                            fileTransferUnavailableReason = sessionControlUnavailableReason(
                                state.connectionStatus == ConnectionStatus.CONNECTED,
                                SessionPermissionPolicy.checkFileTransfer(state.permissions),
                            ),
                            actionStatus = state.companionFeedback?.message,
                            actionFailed = state.companionFeedback?.failed == true,
                            canUndo = !state.companionLoading && state.companionFeedback?.validUndo(state.companionSnapshot) != null,
                            onUndo = { viewModel.undoDesktopMove() },
                            diagnosticReport = diagnosticReport,
                            diagnosticsAdvanced = config.features.developerMode,
                            virtualDisplayLab = config.features.virtualDisplayLab,
                            unlockLab = config.features.unlockLab,
                            notificationBanners = config.app.notificationBanners,
                            onNotificationBannersChange = { enabled -> viewModel.setNotificationBanners(enabled) },
                            notificationContent = state.notificationContentEnabled,
                            onNotificationContentChange = { enabled -> viewModel.setNotificationContent(enabled) },
                            onDiagnosticRetry = diagnosticRetry,
                            onDiagnosticReconnect = { viewModel.retryConnect() },
                            modifier =
                            if (sharedDeck) {
                                Modifier
                                    .align(Alignment.Center)
                                    .fillMaxWidth()
                            } else {
                                Modifier
                                    .align(Alignment.BottomCenter)
                                    .luminaSafeDrawingPadding()
                                    .padding(horizontal = 12.dp, vertical = 12.dp)
                            },
                        )

                        if (settingsOpen) {
                            SessionSettingsDialog(
                                onDismiss = { settingsOpen = false },
                                onComparePerformance = {
                                    settingsOpen = false
                                    comparisonOpen = true
                                },
                                performanceUnavailableReason = when {
                                    !state.nativeVideoSession -> "Connect with the native engine to compare modes."
                                    !sessionInputAvailable -> "Control access is needed to compare modes."
                                    state.companionSnapshot?.streamPerformance == null -> "Update Lumina on your computer to compare modes."
                                    else -> null
                                },
                            )
                        }
                        if (comparisonOpen) {
                            com.lumina.ui.components.session.StreamPerformanceComparisonDialog(
                                performanceComparison,
                                state.companionSnapshot?.streamPerformance?.modes.orEmpty(),
                                viewModel.performanceComparison::start,
                                viewModel.performanceComparison::cancel,
                                viewModel.performanceComparison::apply,
                                onDismiss = {
                                    comparisonOpen = false
                                    settingsOpen = true
                                },
                            )
                        }

                        WhiteboardOverlay(
                            active = state.annotationMode,
                            onSendPaths = { json -> viewModel.sendWhiteboard(json) },
                            modifier = if (sharedDeck) Modifier.fillMaxSize() else desktopViewport,
                        )

                        if (!sharedDeck) {
                            SessionTopOverlay(
                                state = state,
                                config = config,
                                viewModel = viewModel,
                                sessionTitle = sessionTitle,
                                pathLabel = pathLabel,
                                diagnosticReport = diagnosticReport,
                                onDiagnosticRetry = diagnosticRetry,
                                onDiagnosticReconnect = { viewModel.retryConnect() },
                                // Desktop: session tools live in the header; touch devices use the bottom dock.
                                headerTools = {
                                    Row {
                                        if (!prefersOnScreenKeyboard) {
                                            SessionFloatingToolbar(
                                                state = state,
                                                viewModel = viewModel,
                                                pickFile = pickFile,
                                                developerMode = config.features.developerMode,
                                                placement = com.lumina.ui.components.SessionToolbarPlacement.Header,
                                            )
                                        }
                                        IconButton(onClick = { performanceGraphsVisible = !performanceGraphsVisible }) {
                                            Icon(
                                                com.lumina.ui.components.home.OmarchyHomeIcons.Performance,
                                                if (performanceGraphsVisible) "Hide performance graphs" else "Show performance graphs",
                                                Modifier.size(19.dp),
                                                tint = if (performanceGraphsVisible) {
                                                    MaterialTheme.colorScheme.primary
                                                } else {
                                                    MaterialTheme.colorScheme.onSurfaceVariant
                                                },
                                            )
                                        }
                                    }
                                },
                                modifier =
                                Modifier
                                    .align(Alignment.TopCenter)
                                    .fillMaxWidth()
                                    .onSizeChanged { headerHeight = with(density) { it.height.toDp() } }
                                    .luminaSafeDrawingPadding(),
                            )
                        }

                        SessionQueueIndicator(
                            position = state.queuePosition,
                            modifier =
                            Modifier
                                .align(Alignment.TopCenter)
                                .luminaSafeDrawingPadding()
                                .padding(top = 56.dp),
                        )

                        if (!sharedDeck && state.connectionStatus == ConnectionStatus.CONNECTED) {
                            SessionBottomBar(
                                state = state,
                                viewModel = viewModel,
                                pickFile = pickFile,
                                developerMode = config.features.developerMode,
                                showDock = prefersOnScreenKeyboard,
                                modifier =
                                Modifier
                                    .align(Alignment.BottomCenter)
                                    .onSizeChanged { controlsHeight = with(density) { it.height.toDp() } }
                                    .luminaSafeDrawingPadding()
                                    .padding(horizontal = 16.dp, vertical = 16.dp),
                            )
                        }

                        AnimatedVisibility(
                            visible = state.connectionStatus == ConnectionStatus.ERROR,
                            enter = fadeIn(effectsSpec),
                            exit = fadeOut(effectsSpec),
                            modifier = Modifier.align(Alignment.Center),
                        ) {
                            SessionErrorOverlay(
                                message = state.errorMessage ?: stringResource(Res.string.session_something_wrong),
                                onRetry = { viewModel.retryConnect() },
                                onLeave = { viewModel.disconnect() },
                            )
                        }

                        if (!sharedDeck) {
                            performanceOverlay?.invoke(desktopViewport)
                            fileTransferTray(
                                Modifier.align(Alignment.TopEnd).luminaSafeDrawingPadding().padding(
                                    top = headerHeight + 8.dp,
                                    end = 12.dp,
                                ),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Dresses the session in the controlled computer's Omarchy theme once its snapshot reports one. */
@Composable
private fun HostThemed(theme: com.lumina.engine.protocol.DesktopCompanionTheme?, content: @Composable () -> Unit) {
    val host = remember(theme) { theme?.let { com.lumina.ui.theme.hostOmarchyTheme(it.name, it.background, it.foreground, it.accent) } }
    if (host == null) {
        content()
    } else {
        val scheme = remember(host) { host.colorScheme() }
        com.lumina.ui.theme.LuminaTheme(darkTheme = host.dark, colorSchemeOverride = scheme, content = content)
    }
}
