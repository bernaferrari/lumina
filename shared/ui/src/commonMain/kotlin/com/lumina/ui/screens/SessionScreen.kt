package com.lumina.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.HotCornerAction
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.security.SessionPermissionPolicy
import com.lumina.domain.security.allowsInput
import com.lumina.engine.sunshine.SunshineStreamState
import com.lumina.ui.components.HotCornerOverlay
import com.lumina.ui.components.LuminaAmbientBackground
import com.lumina.ui.components.session.InlineSessionPerformanceContent
import com.lumina.ui.components.session.NativeDeckVideo
import com.lumina.ui.components.session.SessionBottomBar
import com.lumina.ui.components.session.SessionConnectionPresentation
import com.lumina.ui.components.session.SessionConnectionStage
import com.lumina.ui.components.session.SessionControlDeck
import com.lumina.ui.components.session.SessionErrorOverlay
import com.lumina.ui.components.session.SessionFileTransferTray
import com.lumina.ui.components.session.SessionFloatingToolbar
import com.lumina.ui.components.session.SessionPerformanceOverlay
import com.lumina.ui.components.session.SessionPictureOnlySurface
import com.lumina.ui.components.session.sessionPictureInPictureSize
import com.lumina.ui.components.session.SessionQueueIndicator
import com.lumina.ui.components.session.SessionTopOverlay
import com.lumina.ui.components.session.rememberInlineSessionKeyboardState
import com.lumina.ui.components.session.SessionVideoRegion
import com.lumina.ui.components.session.SunshineViewportTransform
import com.lumina.ui.render.SunshineVideoSurface
import com.lumina.ui.components.session.resolveHostTheme
import com.lumina.ui.components.session.resolveSessionAppearance
import com.lumina.ui.components.session.sessionControlUnavailableReason
import com.lumina.ui.components.session.sessionDiagnosticReportFor
import com.lumina.ui.config.collectConfigAsState
import com.lumina.ui.platform.CompanionSystemBars
import com.lumina.ui.platform.FILE_PICKER_UNAVAILABLE
import com.lumina.ui.platform.FILE_STAGING_FAILED
import com.lumina.ui.platform.KeepSessionScreenAwake
import com.lumina.ui.platform.ObserveSessionWindow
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
import com.lumina.ui.text.asString
import com.lumina.ui.text.resolve
import com.lumina.ui.theme.LuminaExpressiveMotion
import com.lumina.ui.viewmodel.SessionViewModel
import com.lumina.ui.viewmodel.connectivityPathLabel
import com.lumina.ui.viewmodel.supportsRemoteFiles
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
    val l10nFinishTheUpdateIn = stringResource(Res.string.screens_finish_the_update_in_lumina_before)
    val l10nCouldnTReceiveThe = stringResource(Res.string.screens_couldn_t_receive_the_computer_s)
    val l10nConnectWithTheNative = stringResource(Res.string.screens_connect_with_the_native_engine_to)
    val l10nControlAccessIsNeeded = stringResource(Res.string.screens_control_access_is_needed_to_compare)
    val l10nUpdateLuminaOnYour = stringResource(Res.string.screens_update_lumina_on_your_computer_to)
    val l10nHidePerformanceGraphs = stringResource(Res.string.screens_hide_performance_graphs)
    val l10nShowPerformanceGraphs = stringResource(Res.string.screens_show_performance_graphs)
    val connection by viewModel.connectionState.collectAsState()
    val input by viewModel.inputState.collectAsState()
    val display by viewModel.displayState.collectAsState()
    val transfers by viewModel.transferState.collectAsState()
    val companion by viewModel.companionState.collectAsState()
    val media by viewModel.mediaState.collectAsState()
    val tools by viewModel.toolsState.collectAsState()
    val video by viewModel.videoState.collectAsState()
    val performanceComparison by viewModel.performanceComparison.state.collectAsState()
    val iconLoader = remember(viewModel, connection.hostId, connection.connectionStatus, companion.companionSnapshot?.generation) {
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
    val configRepository: ConfigRepository = koinInject()
    val config by configRepository.collectConfigAsState()
    val diagnosticReport = if (config.features.developerMode) {
        val performance by viewModel.performanceState.collectAsState()
        remember(connection, performance, video, sunshineState) {
            sessionDiagnosticReportFor(connection, performance, video, sunshineState)
        }
    } else {
        null
    }
    val diagnosticRetry: () -> Unit = {
        when {
            video.sunshineErrorMessage != null && video.sunshineIdentityAvailable -> {
                viewModel.startSunshineStream()
            }
            video.sunshineErrorMessage != null -> {
                viewModel.probeSunshine()
            }
            else -> {
                viewModel.retryConnect()
            }
        }
    }
    val privacyLocked = com.lumina.ui.security.LocalAppPrivacyLocked.current
    var appForeground by remember { mutableStateOf(true) }
    ObserveSessionStreamBackground(
        onBackground = {
            appForeground = false
            viewModel.onSessionBackground()
        },
        onForeground = { appForeground = true },
    )
    LaunchedEffect(privacyLocked, appForeground) {
        if (privacyLocked || !appForeground) {
            viewModel.onSessionBackground()
        } else {
            viewModel.onSessionForeground()
        }
    }
    TrackInteractionSurface(
        surface = "screen.session",
        attrs = mapOf("host_id" to hostId),
    )
    if (input.keyboardSheetVisible) {
        TrackInteractionSurface(surface = "sheet.remote_keyboard")
    }
    if (input.touchBarSheetVisible) {
        TrackInteractionSurface(surface = "sheet.touch_bar")
    }
    if (transfers.finderVisible) {
        TrackInteractionSurface(surface = "sheet.remote_finder")
    }
    if (display.viewportPresetBarVisible) {
        TrackInteractionSurface(surface = "bar.viewport_presets")
    }
    val windowHost = rememberSessionWindowHost()
    val snackbarHostState = remember { SnackbarHostState() }
    val snackbarScope = rememberCoroutineScope()
    val effectsSpec = LuminaExpressiveMotion.defaultEffectsSpec<Float>()
    val pickFile =
        rememberFilePickerLauncher(selection = viewModel::beginToolbarUpload) { owner, path ->
            when {
                path == FILE_PICKER_UNAVAILABLE -> viewModel.notifyFilePickerUnavailable()
                path == FILE_STAGING_FAILED -> viewModel.notifyFileStagingFailed()
                path.isNotBlank() -> viewModel.uploadToolbarFile(owner, path)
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
        rememberImagePickerLauncher(selection = viewModel::beginToolbarUpload) { owner, path ->
            when {
                path == FILE_STAGING_FAILED -> viewModel.notifyFileStagingFailed()
                path.isNotBlank() -> viewModel.uploadToolbarFile(owner, path)
            }
        }

    KeepSessionScreenAwake(connection.connectionStatus == ConnectionStatus.CONNECTED)

    val nativePictureSize by remember(viewModel) {
        viewModel.frameFlow.map {
            it?.takeIf { frame -> frame.isDecodedPicture && frame.width > 0 && frame.height > 0 }
                ?.let { frame -> androidx.compose.ui.unit.IntSize(frame.width, frame.height) }
        }.distinctUntilChanged()
    }.collectAsState(initial = null)
    val pipSunshinePicture = (connection.companionMode || connection.sunshineOnly) && !connection.nativeVideoSession
    val pipSunshineSize = if (sunshineState.width > 0 && sunshineState.height > 0) {
        androidx.compose.ui.unit.IntSize(sunshineState.width, sunshineState.height)
    } else {
        null
    }
    val pipPictureSize = sessionPictureInPictureSize(
        overHome = overHome,
        connected = connection.connectionStatus == ConnectionStatus.CONNECTED,
        privacyLocked = privacyLocked,
        nativeVideoSession = connection.nativeVideoSession,
        nativeVideoEnabled = video.nativeVideoEnabled,
        sunshinePicture = pipSunshinePicture,
        sunshineVideoEnabled = video.sunshineVideoEnabled,
        sunshineStreaming = sunshineState.phase == com.lumina.engine.sunshine.SunshineStreamPhase.STREAMING,
        decodedPictureSize = nativePictureSize,
        sunshinePictureSize = pipSunshineSize,
    )

    val appLockRequired = com.lumina.ui.security.LocalAppPrivacyLockEnabled.current
    ObserveSessionWindow(
        connected = connection.connectionStatus == ConnectionStatus.CONNECTED,
        appLockRequired = appLockRequired,
        pictureSize = pipPictureSize,
    )

    DisposableEffect(hostId) {
        onDispose(viewModel::close)
    }

    LaunchedEffect(display.viewportPreset) {
        windowHost.applyPreset(display.viewportPreset)
    }

    DisposableEffect(Unit) {
        onDispose { windowHost.resetToDefault() }
    }

    val fileDropEnabled =
        connection.connectionStatus == ConnectionStatus.CONNECTED &&
            config.features.fileDragDrop &&
            viewModel.beginToolbarUpload() != null &&
            !input.watchOnlyMode
    val sessionFileDropModifier =
        rememberSessionFileDropModifier(fileDropEnabled, viewModel::beginToolbarUpload) { owner, paths ->
            paths.forEach { path -> viewModel.uploadToolbarFile(owner, path) }
        }

    if (!privacyLocked && !com.lumina.ui.platform.PictureInPicture.active) {
        SessionSheets(
            viewModel = viewModel,
            pickFileForFinder = pickFileForFinder,
            chooseFolderForFinder = chooseFolderForFinder,
        )
    }

    LaunchedEffect(hostId) {
        val updateLease = com.lumina.ui.platform.acquireUpdateSession()
        if (updateLease == null) {
            snackbarHostState.showSnackbar(l10nFinishTheUpdateIn)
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
                        snackbarHostState.showSnackbar(effect.message.resolve())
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

    if (privacyLocked) return

    val density = LocalDensity.current
    var headerHeight by remember { mutableStateOf(80.dp) }
    var controlsHeight by remember { mutableStateOf(88.dp) }
    val sessionTitle = com.lumina.ui.text.computerDisplayName(connection.hostDisplayName.ifBlank { hostId })
    val pathLabel = connection.connectionPath?.let { connectivityPathLabel(it) }?.asString()

    // One theme authority (RVW-U): the preference resolves once and every surface
    // consumes the result — system bars, host-themed chrome, and the control deck.
    // The deck's appearance (N10) additionally falls back to the viewer's own
    // MaterialTheme scheme when there is no host theme to match, never a fixed palette.
    val resolvedHostTheme = resolveHostTheme(companion.companionSnapshot?.theme, config.app.matchHostTheme)
    val sessionColorScheme =
        resolveSessionAppearance(companion.companionSnapshot?.theme, config.app.matchHostTheme, MaterialTheme.colorScheme)
    // Every session, VNC and Remote Desktop included, wears its own bars (and takes the
    // whole screen on a phone turned on its side).
    val sessionBackground = if (connection.companionMode || connection.nativeVideoSession) {
        sessionColorScheme.background
    } else {
        MaterialTheme.colorScheme.background
    }
    if (!overHome) {
        CompanionSystemBars(background = sessionBackground, darkIcons = sessionBackground.luminance() > 0.5f)
    }

    val connected = connection.connectionStatus == ConnectionStatus.CONNECTED
    var previouslyConnected by remember(hostId) { mutableStateOf(false) }
    LaunchedEffect(connected) { if (connected) previouslyConnected = true }
    val sharedDeck = connection.companionMode || connection.nativeVideoSession
    val inlineKeyboardState = rememberInlineSessionKeyboardState(hostId)
    val sessionVideoSurface = remember(viewModel) {
        movableContentOf<Modifier, Boolean, (() -> Unit)?> { surfaceModifier, pictureOnly, physicalKeyDown ->
            SessionVideoRegion(viewModel, surfaceModifier, physicalKeyDown, pictureOnly)
        }
    }
    val sunshineVideoSurface = remember(viewModel) {
        movableContentOf<Modifier, SunshineViewportTransform, androidx.compose.ui.unit.IntSize> { surfaceModifier, transform, size ->
            SunshineVideoSurface(
                viewModel.sunshineStreamController,
                surfaceModifier,
                transform.zoom,
                transform.pan.x,
                transform.pan.y,
                size.width,
                size.height,
            )
        }
    }
    val imeOpen = WindowInsets.ime.getBottom(density) > 0 && inlineKeyboardState.focused
    val landscape = LocalWindowInfo.current.containerSize.let { it.width > it.height }
    val bottomChromeVisible = display.toolbarVisible || display.viewportPresetBarVisible
    var settingsOpen by remember(hostId) { mutableStateOf(false) }
    var comparisonOpen by remember(hostId) { mutableStateOf(false) }
    var transfersOpen by remember(hostId) { mutableStateOf(false) }
    var performanceGraphsVisible by remember(hostId) { mutableStateOf(false) }
    var windowsPinned by remember(hostId) { mutableStateOf(false) }
    var windowsDocking by remember(hostId) { mutableStateOf(false) }
    LaunchedEffect(hostId, connection.nativeVideoSession, display.viewportPreset, nativePictureSize, windowsPinned, windowsDocking) {
        if (connection.nativeVideoSession && display.viewportPreset.isFull && !windowsPinned && !windowsDocking) {
            nativePictureSize?.let { windowHost.fitVideo(it.width, it.height) }
        }
    }
    val nativeDeckVideo = if (connection.nativeVideoSession) {
        NativeDeckVideo(
            enabled = video.nativeVideoEnabled,
            changing = video.nativeVideoChanging,
            live = nativePictureSize != null && connected,
            connected = connected,
            connectionStatus = connection.connectionStatus,
            connectionMessage = connection.errorMessage?.asString(),
            error = video.nativeVideoError?.asString(),
            width = nativePictureSize?.width ?: 1280,
            height = nativePictureSize?.height ?: 720,
            touchMode = input.pointerMode == com.lumina.domain.model.RemotePointerMode.ABSOLUTE,
            audioSupported = media.audioSupported,
            audioEnabled = media.audioEnabled,
            onEnabledChange = viewModel::setDesktopVideoEnabled,
            onTouchModeChange = { touch ->
                if (touch != (input.pointerMode == com.lumina.domain.model.RemotePointerMode.ABSOLUTE)) viewModel.togglePointerMode()
            },
            onFit = {
                viewModel.resetViewportTransform()
                if (!windowsPinned && !windowsDocking) nativePictureSize?.let { windowHost.fitVideo(it.width, it.height) }
            },
            onToggleAudio = viewModel::toggleAudio,
            surface = { onPhysicalKeyDown ->
                sessionVideoSurface(Modifier.fillMaxSize(), false, onPhysicalKeyDown)
            },
            viewportTransform = viewModel.viewportTransformFlow,
            onFitWindow = viewModel::fitFocusedWindow,
        )
    } else {
        null
    }
    // The session's authenticated connection can carry literal input (MSG_INPUT on the
    // control stream) whenever it is connected and input is permitted — with or
    // without any video stream. This is the video-free companion input route.
    val sessionInputAvailable = connected && !connection.sunshineOnly && !input.watchOnlyMode && input.permissions.allowsInput()
    if (!com.lumina.ui.platform.PictureInPicture.active) SessionConnectionPresentation(
        title = sessionTitle,
        pathLabel = pathLabel,
        status = connection.connectionStatus,
        errorMessage = connection.errorMessage?.asString(),
        overHome = overHome,
        awaitingAuthentication =
        connection.pendingVncAuth != null || connection.pendingRdpAuth != null || connection.pendingCertTrust != null,
        // Sunshine and surface-dependent native decoders need their output view mounted.
        // Desktop native and bridge decoders can establish a picture while Home remains visible.
        awaitFirstPicture =
        !connection.companionMode && !connection.sunshineOnly && (!connection.nativeVideoSession || video.nativeVideoEnabled),
        pictureRequiresPresentationSurface = connection.nativeVideoSession && nativeVideoRequiresPresentationSurface,
        // Retry/disconnect clear frameFlow. Check its current value too, so an older Compose
        // size observation cannot establish a replacement connection after that clear.
        pictureAvailable = nativePictureSize != null && viewModel.frameFlow.value != null,
        pictureError = video.nativeVideoError?.asString() ?: if (videoStalled) l10nCouldnTReceiveThe else null,
        onCancel = { viewModel.disconnect() },
        onRetry = { viewModel.retryConnect() },
        onReady = onConnected,
        access = connection.accessAsk,
        onAsk = if (viewModel.canAskToConnect || connection.accessAsk != null) ({ viewModel.askToConnect() }) else null,
        onCancelAsk = { viewModel.cancelAskToConnect() },
    )
    if (overHome) return

    if (com.lumina.ui.platform.PictureInPicture.active) {
        val sunshinePicture = pipSunshinePicture
        val videoMounted = connected && when {
            sunshinePicture -> video.sunshineVideoEnabled
            connection.nativeVideoSession -> video.nativeVideoEnabled
            else -> true
        }
        val pictureSize = when {
            sunshinePicture -> pipSunshineSize
            else -> nativePictureSize
        } ?: androidx.compose.ui.unit.IntSize(1280, 720)
        SessionPictureOnlySurface(
            sunshinePicture = sunshinePicture,
            videoMounted = videoMounted,
            pictureSize = pictureSize,
            nativeVideo = { surfaceModifier -> sessionVideoSurface(surfaceModifier, true, null) },
            sunshineVideo = { surfaceModifier, transform, size -> sunshineVideoSurface(surfaceModifier, transform, size) },
        )
        return
    }

    val performanceOverlay: (@Composable (Modifier) -> Unit)? = if (performanceGraphsVisible && connected) {
        { modifier ->
            SessionPerformanceOverlay(
                metrics = viewModel.metricsFlow,
                desktopIdle = videoHealth == VideoHealth.IdleButHealthy,
                resolution = nativePictureSize,
                sunshineStream = sunshineState.takeIf { connection.sunshineOnly || connection.companionMode },
                hostPerformance = companion.companionSnapshot?.streamPerformance,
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
            transfers = transfers,
            connection = connection,
            input = input,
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
                contentWindowInsets = if (sharedDeck) ScaffoldDefaults.contentWindowInsets else WindowInsets(0, 0, 0, 0),
                snackbarHost = { com.lumina.ui.components.LuminaSnackbarHost(snackbarHostState, insetSafeArea = false) },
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
                            .consumeWindowInsets(padding)
                            .then(sessionFileDropModifier),
                    ) {
                        val desktopViewport = Modifier.fillMaxSize().padding(
                            top = if (imeOpen) 0.dp else headerHeight,
                            bottom = if (bottomChromeVisible) controlsHeight else 0.dp,
                        )
                        if (!sharedDeck) {
                            if (connection.connectionStatus == ConnectionStatus.CONNECTED) {
                                sessionVideoSurface(desktopViewport, false, null)
                            } else if (connection.connectionStatus != ConnectionStatus.ERROR) {
                                SessionConnectionStage(
                                    status = connection.connectionStatus,
                                    awaitingAuthentication =
                                    connection.pendingVncAuth != null ||
                                        connection.pendingRdpAuth != null ||
                                        connection.pendingCertTrust != null,
                                    onCancel = { viewModel.disconnect() },
                                    modifier = Modifier.fillMaxSize().padding(top = 80.dp),
                                    title = sessionTitle,
                                    pathLabel = pathLabel,
                                    errorMessage = connection.errorMessage?.asString(),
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
                            onPerformanceGraphsChange = if (connected) ({ performanceGraphsVisible = it }) else null,
                            performanceOverlay = performanceOverlay,
                            visible = companion.companionDeckVisible || connection.nativeVideoSession,
                            videoStalled = videoStalled,
                            videoOnly = connection.sunshineOnly,
                            fullScreen = sharedDeck,
                            nativeVideo = nativeDeckVideo,
                            onChooseDisplay = if (connection.connectionStatus == ConnectionStatus.CONNECTED &&
                                display.displays.isNotEmpty() &&
                                (display.displays.size > 1 || display.displays.none { it.index == display.selectedDisplayIndex })
                            ) {
                                { viewModel.showDisplayPicker() }
                            } else {
                                null
                            },
                            hostName = sessionTitle,
                            favorites = companion.companionFavorites,
                            deckLayout = companion.companionDeckLayout,
                            onToggleFavorite = { viewModel.toggleCompanionFavorite(it) },
                            onMoveFavorite = { key, delta -> viewModel.moveCompanionFavorite(key, delta) },
                            onDeckLayoutChange = { viewModel.setCompanionDeckLayout(it) },
                            snapshot = companion.companionSnapshot,
                            loading = companion.companionLoading,
                            errorMessage = companion.companionErrorMessage?.asString(),
                            sessionColorScheme = sessionColorScheme,
                            watchOnly = input.watchOnlyMode,
                            hostId = connection.hostId,
                            onRefresh = { viewModel.refreshDesktopCompanion() },
                            onReconnect = { viewModel.retryConnect() },
                            onDisconnect = { viewModel.disconnect() },
                            onDismiss = { if (sharedDeck) viewModel.disconnect() else viewModel.closeCompanionDeck() },
                            onInvokeAction = { viewModel.invokeDesktopAction(it) },
                            onLoadIcons = iconLoader,
                            onPreview = { viewModel.requestCompanionPreview() },
                            preview = companion.companionPreview,
                            previewLoading = companion.companionPreviewLoading,
                            previewError = companion.companionPreviewError?.asString(),
                            sunshineController = viewModel.sunshineStreamController,
                            sunshineState = sunshineState,
                            sunshineSurface = sunshineVideoSurface,
                            sunshineVideoEnabled = video.sunshineVideoEnabled,
                            sunshineIdentityAvailable = video.sunshineIdentityAvailable,
                            sunshinePairing = video.sunshinePairing,
                            sunshinePairingPin = video.sunshinePairingPin,
                            sunshineHost = connection.resolvedEndpoint,
                            sunshineError = video.sunshineErrorMessage?.asString(),
                            sessionInputAvailable = sessionInputAvailable,
                            onSessionInput = { viewModel.sendLiteralInput(it) },
                            textSubmissions = companion.companionTextSubmissions,
                            onSubmitText = { target, text, onDecided -> viewModel.submitSessionText(target, text, onDecided) },
                            onRetryText = { target, opId, onDecided -> viewModel.retrySessionText(target, opId, onDecided) },
                            onDismissText = { target, opId -> viewModel.dismissSessionText(target, opId) },
                            onSendToCurrentText = { target, opId, onDecided ->
                                viewModel.sendSessionTextToCurrentFocus(target, opId, onDecided)
                            },
                            inputInterruption = input.literalInputInterruption,
                            onDismissInputInterruption = { viewModel.dismissLiteralInputInterruption() },
                            onSunshineVideoEnabledChange = { viewModel.setSunshineVideoEnabled(it) },
                            onProbeSunshine = { viewModel.probeSunshine() },
                            onBeginSunshinePairing = { viewModel.beginSunshinePairing() },
                            onCancelSunshinePairing = { viewModel.cancelSunshinePairing() },
                            onStartSunshine = { viewModel.startSunshineStream() },
                            onStopSunshine = { viewModel.stopSunshineStream() },
                            onScreenshot = { copy ->
                                if (connection.nativeVideoSession) {
                                    viewModel.takeScreenshot(
                                        copy,
                                    )
                                } else {
                                    viewModel.takeSunshineScreenshot(copy)
                                }
                            },
                            screenshotBusy = media.screenshotBusy,
                            sessionStatusOverlay = if (sharedDeck) {
                                { fileTransferTray(Modifier) }
                            } else {
                                null
                            },
                            onSendImage = pickImage,
                            onSendFile = pickFile,
                            onBrowseRemoteFiles = { viewModel.openRemoteFinder() },
                            onShowFileTransfers = { transfersOpen = true },
                            fileTransferCount = transfers.fileTransfers.size,
                            fileTransferEnabled = connection.supportsRemoteFiles(transfers) &&
                                connection.connectionStatus == ConnectionStatus.CONNECTED &&
                                SessionPermissionPolicy.checkFileTransfer(
                                    input.permissions,
                                ) is com.lumina.domain.security.PermissionDecision.Allow,
                            fileTransferSupported = connection.supportsRemoteFiles(transfers),
                            fileTransferUnavailableReason = sessionControlUnavailableReason(
                                connection.connectionStatus == ConnectionStatus.CONNECTED,
                                SessionPermissionPolicy.checkFileTransfer(input.permissions),
                                supported = connection.supportsRemoteFiles(transfers),
                            ),
                            actionStatus = companion.companionFeedback?.takeUnless { it.dismissMenu }?.message?.asString(),
                            actionFailed = companion.companionFeedback?.failed == true,
                            onDismissActionStatus = if (companion.companionFeedback?.pending == true) {
                                null
                            } else {
                                viewModel::dismissDesktopActionFeedback
                            },
                            actionDismissesMenu = companion.companionFeedback?.dismissMenu == true,
                            actionIsNavigation = companion.companionFeedback?.navigation == true,
                            canUndo =
                            !companion.companionLoading && companion.companionFeedback?.validUndo(companion.companionSnapshot) != null,
                            onUndo = { viewModel.undoDesktopMove() },
                            diagnosticReport = diagnosticReport,
                            diagnosticsAdvanced = config.features.developerMode,
                            virtualDisplayLab = config.features.virtualDisplayLab,
                            unlockLab = config.features.unlockLab,
                            notificationBanners = config.app.notificationBanners,
                            onNotificationBannersChange = { enabled -> viewModel.setNotificationBanners(enabled) },
                            notificationContent = companion.notificationContentEnabled,
                            onNotificationContentChange = { enabled -> viewModel.setNotificationContent(enabled) },
                            onDiagnosticRetry = diagnosticRetry,
                            onDiagnosticReconnect = { viewModel.retryConnect() },
                            modifier =
                            if (sharedDeck) {
                                // The Scaffold pads for the status bar and home indicator only; on a
                                // phone turned sideways the camera cutout sits at a side edge, and the
                                // deck's bar and buttons must clear it (the picture is letterboxed there anyway).
                                Modifier
                                    .align(Alignment.Center)
                                    .fillMaxWidth()
                                    .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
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
                                    !connection.nativeVideoSession -> l10nConnectWithTheNative
                                    !sessionInputAvailable -> l10nControlAccessIsNeeded
                                    companion.companionSnapshot?.streamPerformance == null ->
                                        l10nUpdateLuminaOnYour
                                    else -> null
                                },
                            )
                        }
                        if (comparisonOpen) {
                            com.lumina.ui.components.session.StreamPerformanceComparisonDialog(
                                performanceComparison,
                                companion.companionSnapshot?.streamPerformance?.modes.orEmpty(),
                                viewModel.performanceComparison::start,
                                viewModel.performanceComparison::cancel,
                                viewModel.performanceComparison::apply,
                                onDismiss = {
                                    comparisonOpen = false
                                    settingsOpen = true
                                },
                            )
                        }

                        if (!sharedDeck && !(imeOpen && landscape)) {
                            SessionTopOverlay(
                                config = config,
                                viewModel = viewModel,
                                sessionTitle = sessionTitle,
                                pathLabel = pathLabel,
                                diagnosticReport = diagnosticReport,
                                onDiagnosticRetry = diagnosticRetry,
                                onDiagnosticReconnect = { viewModel.retryConnect() },
                                // Desktop: session tools live in the header; touch devices use the bottom dock.
                                headerTools = if (!prefersOnScreenKeyboard) {
                                    {
                                        SessionFloatingToolbar(
                                            viewModel = viewModel,
                                            pickFile = pickFile,
                                            developerMode = config.features.developerMode,
                                            placement = com.lumina.ui.components.SessionToolbarPlacement.Header,
                                        )
                                    }
                                } else {
                                    null
                                },
                                trailingHeaderTools = if (prefersOnScreenKeyboard && !connection.browserScreenViewOnly) {
                                    {
                                        SessionFloatingToolbar(
                                            viewModel = viewModel,
                                            pickFile = pickFile,
                                            developerMode = config.features.developerMode,
                                            placement = com.lumina.ui.components.SessionToolbarPlacement.MobileMore,
                                            inlineKeyboardState = inlineKeyboardState,
                                        )
                                    }
                                } else {
                                    null
                                },
                                performanceContent = {
                                    InlineSessionPerformanceContent(
                                        metrics = viewModel.metricsFlow,
                                        hostPerformance = companion.companionSnapshot?.streamPerformance,
                                        connected = connected,
                                        resolution = nativePictureSize,
                                        desktopIdle = videoHealth == VideoHealth.IdleButHealthy,
                                        sunshineStream = sunshineState.takeIf { connection.sunshineOnly || connection.companionMode },
                                    )
                                },
                                modifier =
                                Modifier
                                    .align(Alignment.TopCenter)
                                    .fillMaxWidth()
                                    .onSizeChanged { headerHeight = with(density) { it.height.toDp() } },
                            )
                        }

                        SessionQueueIndicator(
                            position = connection.queuePosition,
                            modifier =
                            Modifier
                                .align(Alignment.TopCenter)
                                .luminaSafeDrawingPadding()
                                .padding(top = 56.dp),
                        )

                        if (!sharedDeck && connection.connectionStatus == ConnectionStatus.CONNECTED && bottomChromeVisible) {
                            SessionBottomBar(
                                viewModel = viewModel,
                                pickFile = pickFile,
                                developerMode = config.features.developerMode,
                                showDock = prefersOnScreenKeyboard,
                                inlineKeyboardState = inlineKeyboardState,
                                modifier =
                                if (prefersOnScreenKeyboard) {
                                    Modifier
                                        .align(Alignment.BottomCenter)
                                        .fillMaxWidth()
                                        .onSizeChanged { controlsHeight = with(density) { it.height.toDp() } }
                                        .background(MaterialTheme.colorScheme.surface)
                                        .windowInsetsPadding(
                                            WindowInsets.navigationBars.union(WindowInsets.displayCutout).union(WindowInsets.ime)
                                                .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
                                        )
                                } else {
                                    Modifier
                                        .align(Alignment.BottomCenter)
                                        .onSizeChanged { controlsHeight = with(density) { it.height.toDp() } }
                                        .luminaSafeDrawingPadding()
                                        .padding(horizontal = 16.dp, vertical = 16.dp)
                                },
                            )
                        }

                        AnimatedVisibility(
                            visible = connection.connectionStatus == ConnectionStatus.ERROR && nativeDeckVideo == null,
                            enter = fadeIn(effectsSpec),
                            exit = fadeOut(effectsSpec),
                            modifier = Modifier.align(Alignment.Center),
                        ) {
                            SessionErrorOverlay(
                                message = connection.errorMessage?.asString() ?: stringResource(Res.string.session_something_wrong),
                                previouslyConnected = previouslyConnected,
                                onRetry = { viewModel.retryConnect() },
                                onLeave = { viewModel.disconnect() },
                            )
                        }

                        if (!sharedDeck) {
                            performanceOverlay?.invoke(desktopViewport)
                            fileTransferTray(
                                Modifier.align(Alignment.TopEnd).windowInsetsPadding(
                                    WindowInsets.systemBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Horizontal),
                                ).padding(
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
