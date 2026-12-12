package com.lumina.ui.components.session

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.SessionDiagnosticReport
import com.lumina.engine.sunshine.SunshineStreamState
import com.lumina.ui.components.SessionToolbarPlacement
import com.lumina.ui.platform.luminaSafeDrawingPadding
import com.lumina.ui.platform.prefersOnScreenKeyboard
import com.lumina.ui.res.Res
import com.lumina.ui.res.session_something_wrong
import com.lumina.ui.text.asString
import com.lumina.ui.viewmodel.SessionCompanionState
import com.lumina.ui.viewmodel.SessionConnectionState
import com.lumina.ui.viewmodel.SessionViewModel
import com.lumina.ui.viewmodel.session.VideoHealth
import org.jetbrains.compose.resources.stringResource

/**
 * Legacy (non-deck) session chrome overlays: top status/toolbar bar, queue
 * indicator, bottom bar/dock, error overlay, performance overlay and file tray.
 */
@Composable
internal fun BoxScope.SessionLegacyChromeOverlay(
    viewModel: SessionViewModel,
    config: LuminaConfig,
    connection: SessionConnectionState,
    companion: SessionCompanionState,
    sunshineState: SunshineStreamState,
    sessionTitle: String,
    pathLabel: String?,
    diagnosticReport: SessionDiagnosticReport?,
    diagnosticRetry: () -> Unit,
    pickFile: () -> Unit,
    inlineKeyboardState: InlineSessionKeyboardState,
    connected: Boolean,
    previouslyConnected: Boolean,
    sharedDeck: Boolean,
    imeOpen: Boolean,
    landscape: Boolean,
    bottomChromeVisible: Boolean,
    nativeDeckVideo: NativeDeckVideo?,
    nativePictureSize: IntSize?,
    videoHealth: VideoHealth,
    headerHeight: Dp,
    onHeaderHeightChange: (Dp) -> Unit,
    onControlsHeightChange: (Dp) -> Unit,
    desktopViewport: Modifier,
    effectsSpec: FiniteAnimationSpec<Float>,
    performanceOverlay: (@Composable (Modifier) -> Unit)?,
    fileTransferTray: @Composable (Modifier) -> Unit,
) {
    val density = LocalDensity.current

    if (!sharedDeck && !(imeOpen && landscape)) {
        SessionTopOverlay(
            config = config,
            viewModel = viewModel,
            sessionTitle = sessionTitle,
            pathLabel = pathLabel,
            diagnosticReport = diagnosticReport,
            onDiagnosticRetry = diagnosticRetry,
            onDiagnosticReconnect = { viewModel.retryConnect() },
            headerTools = if (!prefersOnScreenKeyboard) {
                {
                    SessionFloatingToolbar(
                        viewModel = viewModel,
                        pickFile = pickFile,
                        developerMode = config.features.developerMode,
                        placement = SessionToolbarPlacement.Header,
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
                        placement = SessionToolbarPlacement.MobileMore,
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
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .onSizeChanged { onHeaderHeightChange(with(density) { it.height.toDp() }) },
        )
    }

    SessionQueueIndicator(
        position = connection.queuePosition,
        modifier = Modifier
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
            modifier = if (prefersOnScreenKeyboard) {
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .onSizeChanged { onControlsHeightChange(with(density) { it.height.toDp() }) }
                    .background(MaterialTheme.colorScheme.surface)
                    .windowInsetsPadding(
                        WindowInsets.navigationBars.union(WindowInsets.displayCutout).union(WindowInsets.ime)
                            .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
                    )
            } else {
                Modifier
                    .align(Alignment.BottomCenter)
                    .onSizeChanged { onControlsHeightChange(with(density) { it.height.toDp() }) }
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
            Modifier
                .align(Alignment.TopEnd)
                .windowInsetsPadding(
                    WindowInsets.systemBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Horizontal),
                )
                .padding(top = headerHeight + 8.dp, end = 12.dp),
        )
    }
}
