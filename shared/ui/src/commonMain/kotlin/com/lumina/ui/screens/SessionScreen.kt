package com.lumina.ui.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.HotCornerAction
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.security.allowsInput
import com.lumina.engine.protocol.DesktopCompanionTheme
import com.lumina.engine.sunshine.SunshineStreamPhase
import com.lumina.engine.sunshine.SunshineStreamState
import com.lumina.ui.components.HotCornerOverlay
import com.lumina.ui.components.LuminaAmbientBackground
import com.lumina.ui.components.LuminaSnackbarHost
import com.lumina.ui.components.session.SessionConnectionEffects
import com.lumina.ui.components.session.SessionConnectionPresentation
import com.lumina.ui.components.session.SessionConnectionStage
import com.lumina.ui.components.session.SessionDeckHost
import com.lumina.ui.components.session.SessionEventEffects
import com.lumina.ui.components.session.SessionFileTransferTray
import com.lumina.ui.components.session.SessionLegacyChromeOverlay
import com.lumina.ui.components.session.SessionPerformanceOverlay
import com.lumina.ui.components.session.SessionPictureOnlySurface
import com.lumina.ui.components.session.SessionVideoRegion
import com.lumina.ui.components.session.SessionVisibilityEffects
import com.lumina.ui.components.session.SessionWindowEffects
import com.lumina.ui.components.session.SunshineViewportTransform
import com.lumina.ui.components.session.TrackSessionSurfaces
import com.lumina.ui.components.session.buildNativeDeckVideo
import com.lumina.ui.components.session.rememberInlineSessionKeyboardState
import com.lumina.ui.components.session.rememberSessionPickerLaunchers
import com.lumina.ui.components.session.resolveHostTheme
import com.lumina.ui.components.session.resolveSessionAppearance
import com.lumina.ui.components.session.sessionDiagnosticReportFor
import com.lumina.ui.components.session.sessionPictureInPictureSize
import com.lumina.ui.config.collectConfigAsState
import com.lumina.ui.platform.CompanionSystemBars
import com.lumina.ui.platform.PictureInPicture
import com.lumina.ui.platform.canExportReceivedFile
import com.lumina.ui.platform.canExportReceivedFolder
import com.lumina.ui.platform.canRevealReceivedFiles
import com.lumina.ui.platform.nativeVideoRequiresPresentationSurface
import com.lumina.ui.platform.rememberSessionFileDropModifier
import com.lumina.ui.platform.rememberSessionWindowHost
import com.lumina.ui.render.SunshineVideoSurface
import com.lumina.ui.res.Res
import com.lumina.ui.res.screens_couldn_t_receive_the_computer_s
import com.lumina.ui.security.LocalAppPrivacyLocked
import com.lumina.ui.text.asString
import com.lumina.ui.text.computerDisplayName
import com.lumina.ui.theme.LuminaExpressiveMotion
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.theme.hostOmarchyTheme
import com.lumina.ui.viewmodel.SessionViewModel
import com.lumina.ui.viewmodel.connectivityPathLabel
import com.lumina.ui.viewmodel.session.SessionLaunchCredential
import com.lumina.ui.viewmodel.session.VideoHealth
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject

/**
 * Session screen — composition root. Delegates lifecycle effects, deck chrome,
 * legacy overlays, pickers, sheets and rendering to focused composables in
 * [com.lumina.ui.components.session].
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
    val l10nCouldnTReceiveThe = stringResource(Res.string.screens_couldn_t_receive_the_computer_s)

    val connection by viewModel.connectionState.collectAsState()
    val input by viewModel.inputState.collectAsState()
    val display by viewModel.displayState.collectAsState()
    val transfers by viewModel.transferState.collectAsState()
    val companion by viewModel.companionState.collectAsState()
    val media by viewModel.mediaState.collectAsState()
    val video by viewModel.videoState.collectAsState()
    val performanceComparison by viewModel.performanceComparison.state.collectAsState()
    val iconLoader = remember(viewModel, connection.hostId, connection.connectionStatus, companion.companionSnapshot?.generation) {
        viewModel.companionIconLoader()
    }
    val sunshineUiState = remember(viewModel.sunshineStreamController) {
        viewModel.sunshineStreamController.state.map { it.copy(decodedFrames = 0) }.distinctUntilChanged()
    }
    val sunshineState by sunshineUiState.collectAsState(initial = SunshineStreamState())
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
            video.sunshineErrorMessage != null && video.sunshineIdentityAvailable -> viewModel.startSunshineStream()
            video.sunshineErrorMessage != null -> viewModel.probeSunshine()
            else -> viewModel.retryConnect()
        }
    }

    val privacyLocked = LocalAppPrivacyLocked.current
    val windowHost = rememberSessionWindowHost()
    val snackbarHostState = remember { SnackbarHostState() }
    val effectsSpec = LuminaExpressiveMotion.defaultEffectsSpec<Float>()
    val pickers = rememberSessionPickerLaunchers(viewModel)

    val nativePictureSize by remember(viewModel) {
        viewModel.frameFlow.map {
            it?.takeIf { frame -> frame.isDecodedPicture && frame.width > 0 && frame.height > 0 }
                ?.let { frame -> IntSize(frame.width, frame.height) }
        }.distinctUntilChanged()
    }.collectAsState(initial = null)
    val pipSunshinePicture = (connection.companionMode || connection.sunshineOnly) && !connection.nativeVideoSession
    val pipSunshineSize = if (sunshineState.width > 0 && sunshineState.height > 0) {
        IntSize(sunshineState.width, sunshineState.height)
    } else {
        null
    }

    val connected = connection.connectionStatus == ConnectionStatus.CONNECTED
    val pipPictureSize = sessionPictureInPictureSize(
        overHome = overHome,
        connected = connected,
        privacyLocked = privacyLocked,
        nativeVideoSession = connection.nativeVideoSession,
        nativeVideoEnabled = video.nativeVideoEnabled,
        sunshinePicture = pipSunshinePicture,
        sunshineVideoEnabled = video.sunshineVideoEnabled,
        sunshineStreaming = sunshineState.phase == SunshineStreamPhase.STREAMING,
        decodedPictureSize = nativePictureSize,
        sunshinePictureSize = pipSunshineSize,
    )

    SessionVisibilityEffects(viewModel, privacyLocked)
    TrackSessionSurfaces(hostId, input, display, transfers)
    SessionWindowEffects(windowHost, display.viewportPreset, connected, pipPictureSize)
    SessionConnectionEffects(
        hostId = hostId,
        companionMode = companionMode,
        launchCredential = launchCredential,
        onLaunchCredentialConsumed = onLaunchCredentialConsumed,
        onDisconnect = onDisconnect,
        viewModel = viewModel,
        snackbarHostState = snackbarHostState,
    )
    SessionEventEffects(
        viewModel = viewModel,
        snackbarHostState = snackbarHostState,
        onDisconnect = onDisconnect,
        exitRequested = exitRequested,
        onExitRequestHandled = onExitRequestHandled,
    )

    val fileDropEnabled =
        connected &&
            config.features.fileDragDrop &&
            viewModel.beginToolbarUpload() != null &&
            !input.watchOnlyMode
    val sessionFileDropModifier =
        rememberSessionFileDropModifier(fileDropEnabled, viewModel::beginToolbarUpload) { owner, paths ->
            paths.forEach { path -> viewModel.uploadToolbarFile(owner, path) }
        }

    if (!privacyLocked && !PictureInPicture.active) {
        SessionSheets(
            viewModel = viewModel,
            pickFileForFinder = pickers.pickFileForFinder,
            chooseFolderForFinder = pickers.chooseFolderForFinder,
        )
    }
    if (privacyLocked) return

    val density = LocalDensity.current
    var headerHeight by remember { mutableStateOf(80.dp) }
    var controlsHeight by remember { mutableStateOf(88.dp) }
    val sessionTitle = computerDisplayName(connection.hostDisplayName.ifBlank { hostId })
    val pathLabel = connection.connectionPath?.let { connectivityPathLabel(it) }?.asString()

    val resolvedHostTheme = resolveHostTheme(companion.companionSnapshot?.theme, config.app.matchHostTheme)
    val sessionColorScheme =
        resolveSessionAppearance(companion.companionSnapshot?.theme, config.app.matchHostTheme, MaterialTheme.colorScheme)
    val sessionBackground = if (connection.companionMode || connection.nativeVideoSession) {
        sessionColorScheme.background
    } else {
        MaterialTheme.colorScheme.background
    }
    if (!overHome) {
        CompanionSystemBars(background = sessionBackground, darkIcons = sessionBackground.luminance() > 0.5f)
    }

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
        movableContentOf<Modifier, SunshineViewportTransform, IntSize> { surfaceModifier, transform, size ->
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

    val nativeDeckVideo = buildNativeDeckVideo(
        viewModel = viewModel,
        connection = connection,
        input = input,
        media = media,
        video = video,
        connected = connected,
        nativePictureSize = nativePictureSize,
        windowsPinned = windowsPinned,
        windowsDocking = windowsDocking,
        windowHost = windowHost,
        sessionVideoSurface = sessionVideoSurface,
    )
    val sessionInputAvailable = connected && !connection.sunshineOnly && !input.watchOnlyMode && input.permissions.allowsInput()

    if (!PictureInPicture.active) {
        SessionConnectionPresentation(
            title = sessionTitle,
            pathLabel = pathLabel,
            status = connection.connectionStatus,
            errorMessage = connection.errorMessage?.asString(),
            overHome = overHome,
            awaitingAuthentication =
            connection.pendingVncAuth != null || connection.pendingRdpAuth != null || connection.pendingCertTrust != null,
            awaitFirstPicture =
            !connection.companionMode && !connection.sunshineOnly && (!connection.nativeVideoSession || video.nativeVideoEnabled),
            pictureRequiresPresentationSurface = connection.nativeVideoSession && nativeVideoRequiresPresentationSurface,
            pictureAvailable = nativePictureSize != null && viewModel.frameFlow.value != null,
            pictureError = video.nativeVideoError?.asString() ?: if (videoStalled) l10nCouldnTReceiveThe else null,
            onCancel = { viewModel.disconnect() },
            onRetry = { viewModel.retryConnect() },
            onReady = onConnected,
            access = connection.accessAsk,
            onAsk = if (viewModel.canAskToConnect || connection.accessAsk != null) ({ viewModel.askToConnect() }) else null,
            onCancelAsk = { viewModel.cancelAskToConnect() },
        )
    }
    if (overHome) return

    if (PictureInPicture.active) {
        val videoMounted = connected &&
            when {
                pipSunshinePicture -> video.sunshineVideoEnabled
                connection.nativeVideoSession -> video.nativeVideoEnabled
                else -> true
            }
        val pictureSize = (if (pipSunshinePicture) pipSunshineSize else nativePictureSize) ?: IntSize(1280, 720)
        SessionPictureOnlySurface(
            sunshinePicture = pipSunshinePicture,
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

    val fileTransferTray: @Composable (Modifier) -> Unit = { modifier ->
        SessionFileTransferTray(
            transfers = transfers,
            connection = connection,
            input = input,
            expanded = transfersOpen,
            onExpandedChange = { transfersOpen = it },
            onCancel = viewModel::cancelFileTransfer,
            onRetryUpload = pickers.pickFile,
            onRetryDownload = viewModel::openRemoteFinder,
            onDismissTransfer = viewModel::dismissFileTransfer,
            onRetrySavingDownloads = viewModel::retrySavingDownloads,
            folderSaveSupported = remember { canExportReceivedFolder() },
            onExportReceivedFile = if (remember { canExportReceivedFile() || canExportReceivedFolder() }) {
                { viewModel.exportReceivedFile(it) }
            } else {
                null
            },
            onShowReceivedFiles = if (remember { canRevealReceivedFiles() }) {
                viewModel::showReceivedFiles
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
                snackbarHost = { LuminaSnackbarHost(snackbarHostState, insetSafeArea = false) },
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
                        modifier = Modifier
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
                            if (connected) {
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

                        SessionDeckHost(
                            viewModel = viewModel,
                            config = config,
                            connection = connection,
                            input = input,
                            display = display,
                            transfers = transfers,
                            companion = companion,
                            media = media,
                            video = video,
                            sunshineState = sunshineState,
                            performanceComparison = performanceComparison,
                            sessionTitle = sessionTitle,
                            sessionColorScheme = sessionColorScheme,
                            sharedDeck = sharedDeck,
                            connected = connected,
                            videoStalled = videoStalled,
                            sessionInputAvailable = sessionInputAvailable,
                            nativeDeckVideo = nativeDeckVideo,
                            iconLoader = iconLoader,
                            sunshineVideoSurface = sunshineVideoSurface,
                            pickers = pickers,
                            diagnosticReport = diagnosticReport,
                            diagnosticRetry = diagnosticRetry,
                            performanceGraphsVisible = performanceGraphsVisible,
                            onPerformanceGraphsChange = { performanceGraphsVisible = it },
                            performanceOverlay = performanceOverlay,
                            fileTransferTray = fileTransferTray,
                            windowsPinned = windowsPinned,
                            onWindowsPinnedChange = {
                                if (windowsPinned != it) windowsDocking = true
                                windowsPinned = it
                            },
                            onWindowsDockingTransitionChange = { windowsDocking = it },
                            settingsOpen = settingsOpen,
                            onSettingsOpenChange = { settingsOpen = it },
                            comparisonOpen = comparisonOpen,
                            onComparisonOpenChange = { comparisonOpen = it },
                            onShowFileTransfers = { transfersOpen = true },
                        )

                        SessionLegacyChromeOverlay(
                            viewModel = viewModel,
                            config = config,
                            connection = connection,
                            companion = companion,
                            sunshineState = sunshineState,
                            sessionTitle = sessionTitle,
                            pathLabel = pathLabel,
                            diagnosticReport = diagnosticReport,
                            diagnosticRetry = diagnosticRetry,
                            pickFile = pickers.pickFile,
                            inlineKeyboardState = inlineKeyboardState,
                            connected = connected,
                            previouslyConnected = previouslyConnected,
                            sharedDeck = sharedDeck,
                            imeOpen = imeOpen,
                            landscape = landscape,
                            bottomChromeVisible = bottomChromeVisible,
                            nativeDeckVideo = nativeDeckVideo,
                            nativePictureSize = nativePictureSize,
                            videoHealth = videoHealth,
                            headerHeight = headerHeight,
                            onHeaderHeightChange = { headerHeight = it },
                            onControlsHeightChange = { controlsHeight = it },
                            desktopViewport = desktopViewport,
                            effectsSpec = effectsSpec,
                            performanceOverlay = performanceOverlay,
                            fileTransferTray = fileTransferTray,
                        )
                    }
                }
            }
        }
    }
}

/** Dresses the session in the controlled computer's Omarchy theme once its snapshot reports one. */
@Composable
private fun HostThemed(theme: DesktopCompanionTheme?, content: @Composable () -> Unit) {
    val host = remember(theme) { theme?.let { hostOmarchyTheme(it.name, it.background, it.foreground, it.accent) } }
    if (host == null) {
        content()
    } else {
        val scheme = remember(host) { host.colorScheme() }
        LuminaTheme(darkTheme = host.dark, colorSchemeOverride = scheme, content = content)
    }
}
