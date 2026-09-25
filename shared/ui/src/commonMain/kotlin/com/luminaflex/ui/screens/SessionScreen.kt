package com.luminaflex.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.ConnectionStatus
import com.luminaflex.domain.model.HotCornerAction
import com.luminaflex.domain.model.LuminaConfig
import com.luminaflex.domain.repository.ConfigRepository
import com.luminaflex.domain.security.SessionPermissionPolicy
import com.luminaflex.engine.sunshine.SunshineStreamState
import com.luminaflex.ui.components.HotCornerOverlay
import com.luminaflex.ui.components.LuminaAmbientBackground
import com.luminaflex.ui.components.LuminaDisplayPickerSheet
import com.luminaflex.ui.components.LuminaRemoteFinderSheet
import com.luminaflex.ui.components.LuminaRemoteKeyboardSheet
import com.luminaflex.ui.components.LuminaTouchBarSheet
import com.luminaflex.ui.components.WhiteboardOverlay
import com.luminaflex.ui.components.session.SessionAuthDialogs
import com.luminaflex.ui.components.session.SessionBottomBar
import com.luminaflex.ui.components.session.SessionChatSheet
import com.luminaflex.ui.components.session.SessionConnectionStage
import com.luminaflex.ui.components.session.SessionConnectDialog
import com.luminaflex.ui.components.session.SessionControlDeck
import com.luminaflex.ui.components.session.SessionErrorOverlay
import com.luminaflex.ui.components.session.SessionPermissionDialog
import com.luminaflex.ui.components.session.SessionQueueIndicator
import com.luminaflex.ui.components.session.SessionTopOverlay
import com.luminaflex.ui.components.session.SessionTunnelSheet
import com.luminaflex.ui.components.session.SessionVideoRegion
import com.luminaflex.ui.components.session.companionTheme
import com.luminaflex.ui.components.session.sessionControlUnavailableReason
import com.luminaflex.ui.components.session.sessionDiagnosticReportFor
import com.luminaflex.ui.platform.CompanionSystemBars
import com.luminaflex.ui.platform.FILE_PICKER_UNAVAILABLE
import com.luminaflex.ui.platform.FILE_STAGING_FAILED
import com.luminaflex.ui.platform.ObserveSessionPictureInPicture
import com.luminaflex.ui.platform.TrackInteractionSurface
import com.luminaflex.ui.platform.luminaSafeDrawingPadding
import com.luminaflex.ui.platform.rememberFilePickerLauncher
import com.luminaflex.ui.platform.rememberImagePickerLauncher
import com.luminaflex.ui.platform.rememberSessionFileDropModifier
import com.luminaflex.ui.platform.rememberSessionWindowHost
import com.luminaflex.ui.res.*
import com.luminaflex.ui.security.ObserveAppBackground
import com.luminaflex.ui.theme.LuminaExpressiveMotion
import com.luminaflex.ui.viewmodel.SessionViewModel
import com.luminaflex.ui.viewmodel.connectivityPathLabel
import com.luminaflex.ui.viewmodel.session.SessionLaunchCredential
import com.luminaflex.ui.viewmodel.session.validUndo
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject

/**
 * Session screen — composition root. Assembles the video region, top status
 * cluster, bottom control bar, and connection-failed overlay from the focused
 * composables in [com.luminaflex.ui.components.session]. All rendering, gesture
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
    val sunshineUiState = remember(viewModel.sunshineStreamController) {
        // The screen renders phase and dimensions, not the per-frame counter.
        viewModel.sunshineStreamController.state.map { it.copy(decodedFrames = 0) }.distinctUntilChanged()
    }
    val sunshineState by sunshineUiState.collectAsState(initial = SunshineStreamState())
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
    ObserveAppBackground(
        onBackground = { viewModel.stopSunshineStream() },
        onForeground = { viewModel.resumeSunshineStream() },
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
    val effectsSpec = LuminaExpressiveMotion.defaultEffectsSpec<Float>()
    val pickFile =
        rememberFilePickerLauncher { path ->
            when {
                path == FILE_PICKER_UNAVAILABLE -> viewModel.notifyFilePickerUnavailable()
                path == FILE_STAGING_FAILED -> viewModel.notifyFileStagingFailed()
                path.isNotBlank() -> viewModel.uploadFile(path)
            }
        }
    val pickFileForFinder =
        rememberFilePickerLauncher { path ->
            when {
                path == FILE_PICKER_UNAVAILABLE -> viewModel.notifyFilePickerUnavailable()
                path == FILE_STAGING_FAILED -> viewModel.notifyFileStagingFailed()
                path.isNotBlank() -> viewModel.uploadToRemoteFinderDirectory(path)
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
                    com.luminaflex.ui.platform
                        .readClipboardContent()
            ) {
                is com.luminaflex.ui.platform.ClipboardContent.Text -> content.value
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
        viewModel.connect(hostId = hostId, companionMode = companionMode, launchCredential = launchCredential)
        onLaunchCredentialConsumed()
    }

    LaunchedEffect(viewModel) {
        viewModel.container.sideEffectFlow.collect { effect ->
            when (effect) {
                is com.luminaflex.ui.viewmodel.SessionSideEffect.Disconnected -> onDisconnect()
                is com.luminaflex.ui.viewmodel.SessionSideEffect.ShowToast -> {
                    snackbarHostState.showSnackbar(effect.message)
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

    val companionBackground = companionTheme(state.companionSnapshot?.theme).background
    if (state.companionMode) {
        CompanionSystemBars(
            background = companionBackground,
            darkIcons = companionBackground.luminance() > 0.5f,
        )
    }

    val connected = state.connectionStatus == ConnectionStatus.CONNECTED
    LaunchedEffect(connected) { if (connected) onConnected() }
    if (overHome) {
        // Until the first frame arrives, the computer list stays visible underneath. Password and
        // identity prompts come from SessionAuthDialogs above; this covers progress and failure.
        val prompting = state.pendingVncAuth != null || state.pendingRdpAuth != null || state.pendingCertTrust != null
        if (!prompting) {
            SessionConnectDialog(
                title = sessionTitle,
                pathLabel = pathLabel,
                status = state.connectionStatus,
                errorMessage = state.errorMessage,
                onCancel = { viewModel.disconnect() },
                onRetry = { viewModel.retryConnect() },
            )
        }
        return
    }

    LuminaAmbientBackground {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
            containerColor = if (state.companionMode) companionBackground else MaterialTheme.colorScheme.background,
        ) { padding ->
            HotCornerOverlay(
                enabled = config.features.hotCorners,
                onAction = { action ->
                    when (action) {
                        HotCornerAction.TOGGLE_TOOLBAR -> viewModel.toggleToolbar()
                        HotCornerAction.TOGGLE_CURTAIN -> viewModel.toggleCurtainMode()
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
                    if (!state.companionMode) {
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
                        visible = state.companionDeckVisible,
                        fullScreen = state.companionMode,
                        hostName = sessionTitle,
                        favorites = state.companionFavorites,
                        deckLayout = state.companionDeckLayout,
                        onToggleFavorite = { viewModel.toggleCompanionFavorite(it) },
                        onMoveFavorite = { key, delta -> viewModel.moveCompanionFavorite(key, delta) },
                        onDeckLayoutChange = { viewModel.setCompanionDeckLayout(it) },
                        snapshot = state.companionSnapshot,
                        loading = state.companionLoading,
                        errorMessage = state.companionErrorMessage,
                        watchOnly = state.watchOnlyMode,
                        onRefresh = { viewModel.refreshDesktopCompanion() },
                        onReconnect = { viewModel.retryConnect() },
                        onDismiss = { if (state.companionMode) viewModel.disconnect() else viewModel.closeCompanionDeck() },
                        onInvokeAction = { viewModel.invokeDesktopAction(it) },
                        onPreview = { viewModel.requestCompanionPreview() },
                        preview = state.companionPreview,
                        previewLoading = state.companionPreviewLoading,
                        previewError = state.companionPreviewError,
                        sunshineController = viewModel.sunshineStreamController,
                        sunshineState = sunshineState,
                        sunshineIdentityAvailable = state.sunshineIdentityAvailable,
                        sunshinePairing = state.sunshinePairing,
                        sunshinePairingPin = state.sunshinePairingPin,
                        sunshineHost = state.resolvedEndpoint,
                        sunshineError = state.sunshineErrorMessage,
                        sunshineVideoEnabled = state.sunshineVideoEnabled,
                        onSunshineVideoEnabledChange = { viewModel.setSunshineVideoEnabled(it) },
                        onProbeSunshine = { viewModel.probeSunshine() },
                        onBeginSunshinePairing = { viewModel.beginSunshinePairing() },
                        onCancelSunshinePairing = { viewModel.cancelSunshinePairing() },
                        onStartSunshine = { viewModel.startSunshineStream() },
                        onStopSunshine = { viewModel.stopSunshineStream() },
                        onScreenshot = { copy -> viewModel.takeSunshineScreenshot(copy) },
                        screenshotBusy = state.screenshotBusy,
                        onSendImage = pickImage,
                        fileTransferEnabled = state.connectionStatus == ConnectionStatus.CONNECTED &&
                            SessionPermissionPolicy.checkFileTransfer(
                                state.permissions,
                            ) is com.luminaflex.domain.security.PermissionDecision.Allow,
                        fileTransferUnavailableReason = sessionControlUnavailableReason(
                            state.connectionStatus == ConnectionStatus.CONNECTED,
                            SessionPermissionPolicy.checkFileTransfer(state.permissions),
                        ),
                        actionStatus = state.companionFeedback?.message,
                        canUndo = !state.companionLoading && state.companionFeedback?.validUndo(state.companionSnapshot) != null,
                        onUndo = { viewModel.undoDesktopMove() },
                        diagnosticReport = diagnosticReport,
                        diagnosticsAdvanced = config.features.developerMode,
                        onDiagnosticRetry = diagnosticRetry,
                        onDiagnosticReconnect = { viewModel.retryConnect() },
                        modifier =
                        if (state.companionMode) {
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

                    WhiteboardOverlay(
                        active = state.annotationMode,
                        onSendPaths = { json -> viewModel.sendWhiteboard(json) },
                        modifier = if (state.companionMode) Modifier.fillMaxSize() else desktopViewport,
                    )

                    if (!state.companionMode) {
                        SessionTopOverlay(
                            state = state,
                            config = config,
                            viewModel = viewModel,
                            sessionTitle = sessionTitle,
                            pathLabel = pathLabel,
                            diagnosticReport = diagnosticReport,
                            onDiagnosticRetry = diagnosticRetry,
                            onDiagnosticReconnect = { viewModel.retryConnect() },
                            modifier =
                            Modifier
                                .align(Alignment.TopCenter)
                                .fillMaxWidth()
                                .onSizeChanged { headerHeight = with(density) { it.height.toDp() } }
                                .luminaSafeDrawingPadding()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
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

                    if (!state.companionMode && state.connectionStatus == ConnectionStatus.CONNECTED) {
                        SessionBottomBar(
                            state = state,
                            viewModel = viewModel,
                            pickFile = pickFile,
                            developerMode = config.features.developerMode,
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
                }
            }
        }
    }
}
