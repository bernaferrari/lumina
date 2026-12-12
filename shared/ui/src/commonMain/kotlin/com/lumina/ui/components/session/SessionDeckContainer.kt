package com.lumina.ui.components.session

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.RemotePointerMode
import com.lumina.domain.model.SessionDiagnosticReport
import com.lumina.domain.security.PermissionDecision
import com.lumina.domain.security.SessionPermissionPolicy
import com.lumina.engine.protocol.DesktopCompanionAsset
import com.lumina.engine.sunshine.SunshineStreamState
import com.lumina.ui.platform.SessionWindowHost
import com.lumina.ui.platform.luminaSafeDrawingPadding
import com.lumina.ui.res.Res
import com.lumina.ui.res.screens_connect_with_the_native_engine_to
import com.lumina.ui.res.screens_control_access_is_needed_to_compare
import com.lumina.ui.res.screens_update_lumina_on_your_computer_to
import com.lumina.ui.screens.SessionSettingsDialog
import com.lumina.ui.text.asString
import com.lumina.ui.viewmodel.SessionCompanionState
import com.lumina.ui.viewmodel.SessionConnectionState
import com.lumina.ui.viewmodel.SessionDisplayState
import com.lumina.ui.viewmodel.SessionInputState
import com.lumina.ui.viewmodel.SessionMediaState
import com.lumina.ui.viewmodel.SessionTransferState
import com.lumina.ui.viewmodel.SessionVideoState
import com.lumina.ui.viewmodel.SessionViewModel
import com.lumina.ui.viewmodel.session.StreamPerformanceState
import com.lumina.ui.viewmodel.session.validUndo
import com.lumina.ui.viewmodel.supportsRemoteFiles
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun buildNativeDeckVideo(
    viewModel: SessionViewModel,
    connection: SessionConnectionState,
    input: SessionInputState,
    media: SessionMediaState,
    video: SessionVideoState,
    connected: Boolean,
    nativePictureSize: IntSize?,
    windowsPinned: Boolean,
    windowsDocking: Boolean,
    windowHost: SessionWindowHost,
    sessionVideoSurface: @Composable (Modifier, Boolean, (() -> Unit)?) -> Unit,
): NativeDeckVideo? {
    if (!connection.nativeVideoSession) return null
    return NativeDeckVideo(
        enabled = video.nativeVideoEnabled,
        changing = video.nativeVideoChanging,
        live = nativePictureSize != null && connected,
        connected = connected,
        connectionStatus = connection.connectionStatus,
        connectionMessage = connection.errorMessage?.asString(),
        error = video.nativeVideoError?.asString(),
        width = nativePictureSize?.width ?: 1280,
        height = nativePictureSize?.height ?: 720,
        touchMode = input.pointerMode == RemotePointerMode.ABSOLUTE,
        audioSupported = media.audioSupported,
        audioEnabled = media.audioEnabled,
        onEnabledChange = viewModel::setDesktopVideoEnabled,
        onTouchModeChange = { touch ->
            if (touch != (input.pointerMode == RemotePointerMode.ABSOLUTE)) viewModel.togglePointerMode()
        },
        onFit = {
            viewModel.resetViewportTransform()
            if (!windowsPinned && !windowsDocking) {
                nativePictureSize?.let { windowHost.fitVideo(it.width, it.height) }
            }
        },
        onToggleAudio = viewModel::toggleAudio,
        surface = { onPhysicalKeyDown ->
            sessionVideoSurface(Modifier.fillMaxSize(), false, onPhysicalKeyDown)
        },
        viewportTransform = viewModel.viewportTransformFlow,
        onFitWindow = viewModel::fitFocusedWindow,
    )
}

@Composable
internal fun BoxScope.SessionDeckHost(
    viewModel: SessionViewModel,
    config: LuminaConfig,
    connection: SessionConnectionState,
    input: SessionInputState,
    display: SessionDisplayState,
    transfers: SessionTransferState,
    companion: SessionCompanionState,
    media: SessionMediaState,
    video: SessionVideoState,
    sunshineState: SunshineStreamState,
    performanceComparison: StreamPerformanceState,
    sessionTitle: String,
    sessionColorScheme: ColorScheme,
    sharedDeck: Boolean,
    connected: Boolean,
    videoStalled: Boolean,
    sessionInputAvailable: Boolean,
    nativeDeckVideo: NativeDeckVideo?,
    iconLoader: (suspend (List<String>) -> Result<List<DesktopCompanionAsset>>)?,
    sunshineVideoSurface: @Composable (Modifier, SunshineViewportTransform, IntSize) -> Unit,
    pickers: SessionPickerLaunchers,
    diagnosticReport: SessionDiagnosticReport?,
    diagnosticRetry: () -> Unit,
    performanceGraphsVisible: Boolean,
    onPerformanceGraphsChange: (Boolean) -> Unit,
    performanceOverlay: (@Composable (Modifier) -> Unit)?,
    fileTransferTray: @Composable (Modifier) -> Unit,
    windowsPinned: Boolean,
    onWindowsPinnedChange: (Boolean) -> Unit,
    onWindowsDockingTransitionChange: (Boolean) -> Unit,
    settingsOpen: Boolean,
    onSettingsOpenChange: (Boolean) -> Unit,
    comparisonOpen: Boolean,
    onComparisonOpenChange: (Boolean) -> Unit,
    onShowFileTransfers: () -> Unit,
) {
    SessionControlDeck(
        windowsPinned = windowsPinned,
        onWindowsPinnedChange = onWindowsPinnedChange,
        onWindowsDockingTransitionChange = onWindowsDockingTransitionChange,
        onOpenSettings = { onSettingsOpenChange(true) },
        performanceGraphsVisible = performanceGraphsVisible,
        onPerformanceGraphsChange = if (connected) onPerformanceGraphsChange else null,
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
        onToggleFavorite = viewModel::toggleCompanionFavorite,
        onMoveFavorite = viewModel::moveCompanionFavorite,
        onDeckLayoutChange = viewModel::setCompanionDeckLayout,
        snapshot = companion.companionSnapshot,
        loading = companion.companionLoading,
        errorMessage = companion.companionErrorMessage?.asString(),
        sessionColorScheme = sessionColorScheme,
        watchOnly = input.watchOnlyMode,
        hostId = connection.hostId,
        onRefresh = viewModel::refreshDesktopCompanion,
        onReconnect = viewModel::retryConnect,
        onDisconnect = viewModel::disconnect,
        onDismiss = { if (sharedDeck) viewModel.disconnect() else viewModel.closeCompanionDeck() },
        onInvokeAction = viewModel::invokeDesktopAction,
        onLoadIcons = iconLoader,
        onPreview = viewModel::requestCompanionPreview,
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
        onSessionInput = viewModel::sendLiteralInput,
        textSubmissions = companion.companionTextSubmissions,
        onSubmitText = viewModel::submitSessionText,
        onRetryText = viewModel::retrySessionText,
        onDismissText = viewModel::dismissSessionText,
        onSendToCurrentText = viewModel::sendSessionTextToCurrentFocus,
        inputInterruption = input.literalInputInterruption,
        onDismissInputInterruption = viewModel::dismissLiteralInputInterruption,
        onSunshineVideoEnabledChange = viewModel::setSunshineVideoEnabled,
        onProbeSunshine = viewModel::probeSunshine,
        onBeginSunshinePairing = viewModel::beginSunshinePairing,
        onCancelSunshinePairing = viewModel::cancelSunshinePairing,
        onStartSunshine = viewModel::startSunshineStream,
        onStopSunshine = viewModel::stopSunshineStream,
        onScreenshot = { copy ->
            if (connection.nativeVideoSession) {
                viewModel.takeScreenshot(copy)
            } else {
                viewModel.takeSunshineScreenshot(copy)
            }
        },
        screenshotBusy = media.screenshotBusy,
        sessionStatusOverlay = if (sharedDeck) ({ fileTransferTray(Modifier) }) else null,
        onSendImage = pickers.pickImage,
        onSendFile = pickers.pickFile,
        onBrowseRemoteFiles = viewModel::openRemoteFinder,
        onShowFileTransfers = onShowFileTransfers,
        fileTransferCount = transfers.fileTransfers.size,
        fileTransferEnabled = connection.supportsRemoteFiles(transfers) &&
            connection.connectionStatus == ConnectionStatus.CONNECTED &&
            SessionPermissionPolicy.checkFileTransfer(input.permissions) is PermissionDecision.Allow,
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
        canUndo = !companion.companionLoading &&
            companion.companionFeedback?.validUndo(companion.companionSnapshot) != null,
        onUndo = viewModel::undoDesktopMove,
        diagnosticReport = diagnosticReport,
        diagnosticsAdvanced = config.features.developerMode,
        virtualDisplayLab = config.features.virtualDisplayLab,
        unlockLab = config.features.unlockLab,
        notificationBanners = config.app.notificationBanners,
        onNotificationBannersChange = viewModel::setNotificationBanners,
        notificationContent = companion.notificationContentEnabled,
        onNotificationContentChange = viewModel::setNotificationContent,
        onDiagnosticRetry = diagnosticRetry,
        onDiagnosticReconnect = viewModel::retryConnect,
        modifier = if (sharedDeck) {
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
        val connectNative = stringResource(Res.string.screens_connect_with_the_native_engine_to)
        val needControl = stringResource(Res.string.screens_control_access_is_needed_to_compare)
        val updateHost = stringResource(Res.string.screens_update_lumina_on_your_computer_to)
        SessionSettingsDialog(
            onDismiss = { onSettingsOpenChange(false) },
            onComparePerformance = {
                onSettingsOpenChange(false)
                onComparisonOpenChange(true)
            },
            performanceUnavailableReason = when {
                !connection.nativeVideoSession -> connectNative
                !sessionInputAvailable -> needControl
                companion.companionSnapshot?.streamPerformance == null -> updateHost
                else -> null
            },
        )
    }
    if (comparisonOpen) {
        StreamPerformanceComparisonDialog(
            performanceComparison,
            companion.companionSnapshot?.streamPerformance?.modes.orEmpty(),
            viewModel.performanceComparison::start,
            viewModel.performanceComparison::cancel,
            viewModel.performanceComparison::apply,
            onDismiss = {
                onComparisonOpenChange(false)
                onSettingsOpenChange(true)
            },
        )
    }
}
