package com.luminaflex.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Switch
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.ExperimentalMaterial3Api
import com.luminaflex.domain.security.SessionPermissions
import com.luminaflex.ui.components.WhiteboardOverlay
import com.luminaflex.ui.components.whiteboardClearJson
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.luminaflex.ui.components.LuminaRdpPasswordDialog
import com.luminaflex.ui.components.LuminaVncPasswordDialog
import com.luminaflex.domain.model.HotCornerAction
import com.luminaflex.domain.model.LuminaConfig
import com.luminaflex.domain.repository.ConfigRepository
import com.luminaflex.domain.model.ConnectionStatus
import com.luminaflex.domain.model.RemotePointerMode
import com.luminaflex.domain.model.ViewportPreset
import com.luminaflex.engine.protocol.CollaboratorCursor
import com.luminaflex.engine.protocol.ChatMessage
import com.luminaflex.engine.protocol.VideoFrame
import com.luminaflex.ui.components.HotCornerOverlay
import com.luminaflex.ui.components.SessionControlsHint
import com.luminaflex.ui.components.LuminaAmbientBackground
import com.luminaflex.ui.components.LuminaFileTransferProgress
import com.luminaflex.ui.components.LuminaGlassMetricsPanel
import com.luminaflex.ui.components.LuminaLoadingIndicator
import com.luminaflex.ui.components.LuminaPathChip
import com.luminaflex.ui.components.LuminaRemoteFinderSheet
import com.luminaflex.ui.components.LuminaRemoteKeyboardSheet
import com.luminaflex.ui.components.LuminaTouchBarSheet
import com.luminaflex.ui.components.LuminaSessionFloatingToolbar
import com.luminaflex.ui.components.LuminaDisplayPickerSheet
import com.luminaflex.ui.components.LuminaViewportPresetBar
import com.luminaflex.ui.components.sessionStatusHint
import com.luminaflex.ui.platform.ObserveSessionPictureInPicture
import com.luminaflex.ui.platform.FILE_PICKER_UNAVAILABLE
import com.luminaflex.ui.platform.TrackInteractionSurface
import com.luminaflex.ui.platform.FILE_STAGING_FAILED
import com.luminaflex.ui.platform.luminaSafeDrawingPadding
import com.luminaflex.ui.platform.prefersOnScreenKeyboard
import com.luminaflex.ui.platform.supportsTabletViewportGestures
import com.luminaflex.ui.platform.usesGpuVideoSurface
import com.luminaflex.ui.render.GpuVideoSurface
import com.luminaflex.ui.platform.rememberFilePickerLauncher
import com.luminaflex.ui.platform.rememberSessionFileDropModifier
import com.luminaflex.ui.platform.rememberSessionWindowHost
import com.luminaflex.ui.render.VideoFrameRenderer
import com.luminaflex.ui.theme.LocalLuminaExpressiveTokens
import com.luminaflex.ui.theme.LuminaExpressiveMotion
import com.luminaflex.ui.viewmodel.SessionViewModel
import com.luminaflex.ui.viewmodel.connectivityPathLabel
import org.koin.compose.koinInject
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SessionScreen(
    hostId: String,
    onDisconnect: () -> Unit,
    viewModel: SessionViewModel = koinInject(),
) {
    val state by viewModel.container.stateFlow.collectAsState()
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
    val spatialSpec = LuminaExpressiveMotion.defaultSpatialSpec<IntOffset>()
    val effectsSpec = LuminaExpressiveMotion.defaultEffectsSpec<Float>()
    val pickFile = rememberFilePickerLauncher { path ->
        when {
            path == FILE_PICKER_UNAVAILABLE -> viewModel.notifyFilePickerUnavailable()
            path == FILE_STAGING_FAILED -> viewModel.notifyFileStagingFailed()
            path.isNotBlank() -> viewModel.uploadFile(path)
        }
    }
    val pickFileForFinder = rememberFilePickerLauncher { path ->
        when {
            path == FILE_PICKER_UNAVAILABLE -> viewModel.notifyFilePickerUnavailable()
            path == FILE_STAGING_FAILED -> viewModel.notifyFileStagingFailed()
            path.isNotBlank() -> viewModel.uploadToRemoteFinderDirectory(path)
        }
    }

    ObserveSessionPictureInPicture(
        active = state.connectionStatus == ConnectionStatus.CONNECTED,
    )

    DisposableEffect(hostId) {
        onDispose { viewModel.disconnect() }
    }

    LaunchedEffect(state.viewportPreset) {
        windowHost.applyPreset(state.viewportPreset)
    }

    DisposableEffect(Unit) {
        onDispose { windowHost.resetToDefault() }
    }

    val fileDropEnabled = state.connectionStatus == ConnectionStatus.CONNECTED &&
        config.features.fileDragDrop &&
        !state.watchOnlyMode
    val sessionFileDropModifier = rememberSessionFileDropModifier(fileDropEnabled) { paths ->
        paths.forEach { path -> viewModel.uploadFile(path) }
    }
    DisposableEffect(state.connectionStatus, windowHost, config.features.fileDragDrop, state.watchOnlyMode) {
        windowHost.setFileDropHandler(fileDropEnabled) { paths ->
            paths.forEach { path -> viewModel.uploadFile(path) }
        }
        onDispose { windowHost.setFileDropHandler(enabled = false, onFilesDropped = null) }
    }

    LuminaRemoteKeyboardSheet(
        visible = state.keyboardSheetVisible,
        onDismiss = { viewModel.closeKeyboardSheet() },
        onSendText = { text, mode -> viewModel.sendRemoteText(text, mode) },
        onReadClipboard = {
            when (val content = com.luminaflex.ui.platform.readClipboardContent()) {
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

    LuminaVncPasswordDialog(
        visible = state.pendingVncAuth != null,
        displayName = state.pendingVncAuth?.displayName ?: state.hostDisplayName,
        authMode = state.pendingVncAuth?.authMode ?: com.luminaflex.domain.model.VncAuthMode.AUTO,
        initialUsername = state.pendingVncAuth?.username,
        onDismiss = { viewModel.dismissVncAuth() },
        onSubmit = { password, username -> viewModel.submitVncPassword(password, username) },
    )

    LuminaRdpPasswordDialog(
        visible = state.pendingRdpAuth != null,
        displayName = state.pendingRdpAuth?.displayName ?: state.hostDisplayName,
        initialUsername = state.pendingRdpAuth?.username,
        initialDomain = state.pendingRdpAuth?.domain,
        onDismiss = { viewModel.dismissRdpAuth() },
        onSubmit = { password, username, domain ->
            viewModel.submitRdpPassword(password, username, domain)
        },
    )

    state.pendingCertTrust?.let { pending ->
        AlertDialog(
            onDismissRequest = { viewModel.rejectCertTrust() },
            title = { Text("Trust this host?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "You're connecting to ${pending.displayName}. " +
                            "Verify this certificate fingerprint matches the host before continuing.",
                    )
                    Text(
                        text = pending.fingerprint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                Button(onClick = { viewModel.confirmCertTrust() }) {
                    Text("Trust and connect")
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.rejectCertTrust() }) {
                    Text("Cancel")
                }
            },
        )
    }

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
        viewModel.connect(hostId = hostId)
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

    val sessionTitle = state.hostDisplayName.ifBlank { hostId }
    val pathLabel = state.connectionPath?.let { connectivityPathLabel(it) }
    var showControlsHint by rememberSaveable { mutableStateOf(true) }

    LuminaAmbientBackground {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
            containerColor = MaterialTheme.colorScheme.background.copy(alpha = 0f),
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
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .then(sessionFileDropModifier),
            ) {
                val remoteInputEnabled = state.connectionStatus == ConnectionStatus.CONNECTED &&
                    !state.watchOnlyMode

                RemoteDesktopCanvas(
                    frameFlow = viewModel.frameFlow,
                    viewportPreset = state.viewportPreset,
                    smoothScaling = state.smoothScaling,
                    viewportZoom = state.viewportZoom,
                    viewportPanX = state.viewportPanX,
                    viewportPanY = state.viewportPanY,
                    collaboratorCursors = state.collaboratorCursors.values.toList(),
                    connectionStatus = state.connectionStatus,
                    remoteInputEnabled = remoteInputEnabled,
                    pointerMode = state.pointerMode,
                    trackpadCursorX = state.trackpadCursorX,
                    trackpadCursorY = state.trackpadCursorY,
                    collaborationPointerEnabled = state.collaborationEnabled &&
                        state.connectionStatus == ConnectionStatus.CONNECTED,
                    onPointerMove = { x, y, active -> viewModel.reportCursor(x, y, active) },
                    onAbsoluteTap = { x, y -> viewModel.sendAbsoluteTap(x, y) },
                    onAbsoluteMove = { x, y -> viewModel.sendAbsoluteMove(x, y) },
                    onAbsoluteDragStart = { x, y -> viewModel.sendAbsoluteDragStart(x, y) },
                    onAbsoluteDragEnd = { viewModel.sendAbsoluteDragEnd() },
                    onTrackpadTap = { viewModel.sendTrackpadTap() },
                    onTrackpadDrag = { dx, dy, w, h ->
                        viewModel.sendTrackpadDrag(dx, dy, w, h)
                    },
                    onRightClick = { x, y -> viewModel.sendRightClick(x, y) },
                    onMouseScroll = { dx, dy -> viewModel.sendMouseScroll(dx, dy) },
                    onViewportTransform = { zoom, panX, panY ->
                        viewModel.updateViewportTransform(zoom, panX, panY)
                    },
                    modifier = Modifier.fillMaxSize(),
                )
                WhiteboardOverlay(
                    active = state.annotationMode,
                    onSendPaths = { json -> viewModel.sendWhiteboard(json) },
                    modifier = Modifier.fillMaxSize(),
                )

                Column(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .luminaSafeDrawingPadding()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SessionHeaderBar(
                        title = sessionTitle,
                        pathLabel = pathLabel,
                        connectionStatus = state.connectionStatus,
                        onBack = { viewModel.disconnect() },
                        onToggleToolbar = { viewModel.toggleToolbar() },
                        toolbarVisible = state.toolbarVisible,
                    )

                    if (showControlsHint && state.connectionStatus == ConnectionStatus.CONNECTED) {
                        SessionControlsHint(
                            hotCornersEnabled = config.features.hotCorners,
                            onDismiss = { showControlsHint = false },
                        )
                    }

                    if ((state.watchOnlyMode || state.curtainMode) &&
                        state.connectionStatus == ConnectionStatus.CONNECTED
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (state.watchOnlyMode) {
                                LuminaPathChip(label = "Watch only", highlighted = true)
                            }
                            if (state.curtainMode) {
                                LuminaPathChip(label = "Privacy on", highlighted = true)
                            }
                        }
                    }
                    if (state.connectionStatus == ConnectionStatus.CONNECTED) {
                        SessionPermissionControls(
                            permissions = state.permissions,
                            annotationMode = state.annotationMode,
                            onToggleAnnotation = { viewModel.toggleAnnotationMode() },
                            onClearAnnotation = { viewModel.sendWhiteboard(whiteboardClearJson()) },
                            onUpdatePermission = { transform -> viewModel.updatePermission(transform) },
                        )
                    }

                    if (config.features.developerMode) {
                        LuminaGlassMetricsPanel(
                            latencyMs = state.metrics.latencyMs.roundToInt(),
                            fps = state.metrics.fps.roundToInt(),
                            bitrateKbps = state.metrics.bitrateKbps.roundToInt(),
                            statusLabel = sessionStatusLabel(state.connectionStatus),
                            statusActive = state.connectionStatus == ConnectionStatus.CONNECTED,
                            detailLines = buildList {
                                add("Quality · ${state.streamQualityLabel}")
                                if (!state.viewportPreset.isFull) {
                                    add("Window size · ${state.viewportPreset.label}")
                                }
                                state.displays.find { it.index == state.selectedDisplayIndex }?.name?.let {
                                    add("Showing · $it")
                                }
                                if (state.clipboardSyncActive) add("Clipboard · syncing")
                                state.clipboardPreview?.let { add("Remote · ${it.take(40)}") }
                                state.fileTransferStatus?.let { add("Sending · $it") }
                                if (state.watchOnlyMode) {
                                    add("Input · watch only")
                                } else {
                                    add("Pointer · ${state.pointerMode.label}")
                                }
                            },
                        )
                    }
                }

                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .luminaSafeDrawingPadding()
                        .padding(horizontal = 16.dp, vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    LuminaViewportPresetBar(
                        presets = state.availableViewportPresets,
                        selected = state.viewportPreset,
                        visible = state.viewportPresetBarVisible,
                        onSelect = viewModel::selectViewportPreset,
                        onCycle = viewModel::cycleViewportPreset,
                    )

                    state.fileTransferProgress?.let { transfer ->
                        val fraction = if (transfer.totalBytes > 0) {
                            transfer.bytesTransferred.toFloat() / transfer.totalBytes.toFloat()
                        } else {
                            0f
                        }
                        LuminaFileTransferProgress(
                            label = state.fileTransferStatus ?: "Sending file…",
                            progress = { fraction.coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(0.92f),
                        )
                    }

                    AnimatedVisibility(
                        visible = state.toolbarVisible,
                        enter = slideInVertically(spatialSpec) { it / 2 } + fadeIn(effectsSpec),
                        exit = slideOutVertically(spatialSpec) { it / 2 } + fadeOut(effectsSpec),
                    ) {
                        LuminaSessionFloatingToolbar(
                            onDisconnect = { viewModel.disconnect() },
                            onToggleCurtain = { viewModel.toggleCurtainMode() },
                            curtainSupported = (!state.isVncSession && !state.isRdpSession) ||
                                (state.isVncSession && state.vncSftpAvailable),
                            onCycleDisplay = { viewModel.cycleDisplay() },
                            onToggleViewport = { viewModel.toggleViewportPresetBar() },
                            onCycleViewport = { viewModel.cycleViewportPreset() },
                            onClipboard = { viewModel.sendFromClipboard() },
                            onRemoteFinder = { viewModel.openRemoteFinder() },
                            onFileTransfer = pickFile,
                            fileTransferLabel = if (prefersOnScreenKeyboard) "Send photo" else "Send file",
                            clipboardLabel = if (prefersOnScreenKeyboard) "Paste photo" else "Paste now",
                            onToggleCollab = { viewModel.toggleCollaboration() },
                            audioSupported = state.audioSupported,
                            onToggleAudio = { viewModel.toggleAudio() },
                            recordingSupported = state.recordingSupported,
                            recordingEnabled = state.recordingEnabled,
                            onToggleRecording = { viewModel.toggleRecording() },
                            onToggleWatchOnly = { viewModel.toggleWatchOnlyMode() },
                            onTogglePointerMode = { viewModel.togglePointerMode() },
                            pointerMode = state.pointerMode,
                            collaborationSupported = state.collaborationSupported,
                            collaborationEnabled = state.collaborationEnabled,
                            audioEnabled = state.audioEnabled,
                            curtainEnabled = state.curtainMode,
                            watchOnlyMode = state.watchOnlyMode,
                            viewportBarVisible = state.viewportPresetBarVisible,
                            keyboardVisible = state.keyboardSheetVisible,
                            onToggleKeyboard = if (prefersOnScreenKeyboard && !state.watchOnlyMode) {
                                { viewModel.toggleKeyboardSheet() }
                            } else {
                                null
                            },
                            touchBarSupported = state.macVncTarget && !state.watchOnlyMode,
                            touchBarVisible = state.touchBarSheetVisible,
                            onToggleTouchBar = if (state.macVncTarget && !state.watchOnlyMode) {
                                { viewModel.toggleTouchBarSheet() }
                            } else {
                                null
                            },
                            onChat = { viewModel.toggleChat() },
                            chatVisible = state.chatVisible,
                            onScreenshot = { viewModel.takeScreenshot() },
                            onToggleAnnotation = { viewModel.toggleAnnotationMode() },
                            annotationMode = state.annotationMode,
                            onSwitchSides = { viewModel.switchSides() },
                            onToggleReverseScroll = { viewModel.toggleReverseScroll() },
                            reverseScroll = state.reverseScroll,
                            onTunnels = { viewModel.toggleTunnelSheet() },
                        )
                    }
                }

                AnimatedVisibility(
                    visible = state.connectionStatus == ConnectionStatus.ERROR,
                    enter = fadeIn(effectsSpec),
                    exit = fadeOut(effectsSpec),
                    modifier = Modifier.align(Alignment.Center),
                ) {
                    SessionErrorOverlay(
                        message = state.errorMessage ?: "Something went wrong",
                        onRetry = { viewModel.retryConnect() },
                        onLeave = { viewModel.disconnect() },
                    )
                }
            }
            }
        }
    }
}

@Composable
private fun SessionHeaderBar(
    title: String,
    pathLabel: String?,
    connectionStatus: ConnectionStatus,
    onBack: () -> Unit,
    onToggleToolbar: () -> Unit,
    toolbarVisible: Boolean,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f),
        tonalElevation = 3.dp,
        shadowElevation = 4.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "Leave session",
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = sessionStatusHint(connectionStatus),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            pathLabel?.let { label ->
                LuminaPathChip(
                    label = label,
                    highlighted = true,
                    modifier = Modifier.padding(end = 4.dp),
                )
            }
            IconButton(onClick = onToggleToolbar) {
                Icon(
                    imageVector = if (toolbarVisible) Icons.Rounded.Close else Icons.Rounded.Menu,
                    contentDescription = if (toolbarVisible) "Hide controls" else "Show controls",
                )
            }
        }
    }
}

@Composable
private fun SessionErrorOverlay(
    message: String,
    onRetry: () -> Unit,
    onLeave: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .padding(24.dp)
            .fillMaxWidth(0.9f),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 8.dp,
        shadowElevation = 16.dp,
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = "Couldn't connect",
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Text(
                text = "Confirm the host is sharing, awake, and reachable on your network or relay.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                textAlign = TextAlign.Center,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FilledTonalButton(onClick = onLeave) {
                    Text("Go back")
                }
                Button(onClick = onRetry) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "Try again")
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Try again")
                }
            }
        }
    }
}

@Composable
private fun RemoteDesktopCanvas(
    frameFlow: StateFlow<VideoFrame?>,
    viewportPreset: ViewportPreset,
    smoothScaling: Boolean = true,
    viewportZoom: Float = 1f,
    viewportPanX: Float = 0f,
    viewportPanY: Float = 0f,
    collaboratorCursors: List<CollaboratorCursor> = emptyList(),
    connectionStatus: ConnectionStatus,
    remoteInputEnabled: Boolean = false,
    pointerMode: RemotePointerMode = RemotePointerMode.TRACKPAD,
    trackpadCursorX: Float = 0.5f,
    trackpadCursorY: Float = 0.5f,
    collaborationPointerEnabled: Boolean = false,
    onPointerMove: (Float, Float, Boolean) -> Unit = { _, _, _ -> },
    onAbsoluteTap: (Float, Float) -> Unit = { _, _ -> },
    onAbsoluteMove: (Float, Float) -> Unit = { _, _ -> },
    onAbsoluteDragStart: (Float, Float) -> Unit = { _, _ -> },
    onAbsoluteDragEnd: () -> Unit = {},
    onTrackpadTap: () -> Unit = {},
    onTrackpadDrag: (Float, Float, Float, Float) -> Unit = { _, _, _, _ -> },
    onRightClick: (Float, Float) -> Unit = { _, _ -> },
    onMouseScroll: (Int, Int) -> Unit = { _, _ -> },
    onViewportTransform: (Float, Float, Float) -> Unit = { _, _, _ -> },
    modifier: Modifier = Modifier,
) {
    // Only this composable subscribes to frameFlow, so a new frame (up to 60fps)
    // recomposes ONLY the canvas — never the toolbar/status/input handlers in
    // SessionScreen, which observe SessionUiState (no longer carries the frame).
    val frame = frameFlow.collectAsState().value
    val renderer = remember { VideoFrameRenderer() }
    val imageBitmap = remember(frame?.timestampUs) {
        frame?.takeUnless { usesGpuVideoSurface && it.data.isEmpty() }?.let { renderer.render(it) }
    }
    val gpuSurfaceFrame = frame != null && usesGpuVideoSurface && frame.data.isEmpty()
    val phoneFrame = !viewportPreset.isFull
    val tokens = LocalLuminaExpressiveTokens.current
    val transformModifier = if (supportsTabletViewportGestures && viewportZoom > 1f) {
        Modifier.graphicsLayer {
            scaleX = viewportZoom
            scaleY = viewportZoom
            translationX = viewportPanX
            translationY = viewportPanY
        }
    } else {
        Modifier
    }

    Box(
        modifier = modifier.background(MaterialTheme.colorScheme.surfaceContainerLowest),
        contentAlignment = Alignment.Center,
    ) {
        if ((imageBitmap != null || gpuSurfaceFrame) && frame != null) {
            val streamModifier = if (phoneFrame) {
                Modifier
                    .width(viewportPreset.widthDp.dp)
                    .height(viewportPreset.heightDp.dp)
            } else {
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(frame.width.toFloat() / frame.height.toFloat().coerceAtLeast(1f))
            }

            if (phoneFrame) {
                Surface(
                    modifier = streamModifier,
                    shape = RoundedCornerShape(32.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(2.dp, MaterialTheme.colorScheme.outlineVariant),
                    shadowElevation = 12.dp,
                    tonalElevation = 2.dp,
                ) {
                    SessionVideoLayer(
                        frame = frame,
                        imageBitmap = imageBitmap,
                        gpuSurface = gpuSurfaceFrame,
                        frameWidth = frame.width,
                        frameHeight = frame.height,
                        smoothScaling = smoothScaling,
                        viewportZoom = viewportZoom,
                        viewportPanX = viewportPanX,
                        viewportPanY = viewportPanY,
                        collaboratorCursors = collaboratorCursors,
                        remoteInputEnabled = remoteInputEnabled,
                        pointerMode = pointerMode,
                        trackpadCursorX = trackpadCursorX,
                        trackpadCursorY = trackpadCursorY,
                        collaborationPointerEnabled = collaborationPointerEnabled,
                        cursorColor = tokens.gradientPrimary,
                        trackpadCursorColor = MaterialTheme.colorScheme.secondary,
                        onPointerMove = onPointerMove,
                        onAbsoluteTap = onAbsoluteTap,
                        onAbsoluteMove = onAbsoluteMove,
                        onAbsoluteDragStart = onAbsoluteDragStart,
                        onAbsoluteDragEnd = onAbsoluteDragEnd,
                        onTrackpadTap = onTrackpadTap,
                        onTrackpadDrag = onTrackpadDrag,
                        onRightClick = onRightClick,
                        onMouseScroll = onMouseScroll,
                        onViewportTransform = onViewportTransform,
                        modifier = Modifier.fillMaxSize().then(transformModifier),
                    )
                }
            } else {
                SessionVideoLayer(
                    frame = frame,
                    imageBitmap = imageBitmap,
                    gpuSurface = gpuSurfaceFrame,
                    frameWidth = frame.width,
                    frameHeight = frame.height,
                    smoothScaling = smoothScaling,
                    viewportZoom = viewportZoom,
                    viewportPanX = viewportPanX,
                    viewportPanY = viewportPanY,
                    collaboratorCursors = collaboratorCursors,
                    remoteInputEnabled = remoteInputEnabled,
                    pointerMode = pointerMode,
                    trackpadCursorX = trackpadCursorX,
                    trackpadCursorY = trackpadCursorY,
                    collaborationPointerEnabled = collaborationPointerEnabled,
                    cursorColor = tokens.gradientPrimary,
                    trackpadCursorColor = MaterialTheme.colorScheme.secondary,
                    onPointerMove = onPointerMove,
                    onAbsoluteTap = onAbsoluteTap,
                    onAbsoluteMove = onAbsoluteMove,
                    onAbsoluteDragStart = onAbsoluteDragStart,
                    onAbsoluteDragEnd = onAbsoluteDragEnd,
                    onTrackpadTap = onTrackpadTap,
                    onTrackpadDrag = onTrackpadDrag,
                    onRightClick = onRightClick,
                    onMouseScroll = onMouseScroll,
                    onViewportTransform = onViewportTransform,
                    modifier = streamModifier.then(transformModifier),
                )
            }
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                LuminaLoadingIndicator(
                    size = 48.dp,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = connectingMessage(connectionStatus, frame != null),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "Controls appear at the bottom once you're in",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun SessionVideoLayer(
    frame: VideoFrame,
    imageBitmap: ImageBitmap?,
    gpuSurface: Boolean,
    frameWidth: Int,
    frameHeight: Int,
    smoothScaling: Boolean,
    viewportZoom: Float,
    viewportPanX: Float,
    viewportPanY: Float,
    collaboratorCursors: List<CollaboratorCursor>,
    remoteInputEnabled: Boolean,
    pointerMode: RemotePointerMode,
    trackpadCursorX: Float,
    trackpadCursorY: Float,
    collaborationPointerEnabled: Boolean,
    cursorColor: androidx.compose.ui.graphics.Color,
    trackpadCursorColor: androidx.compose.ui.graphics.Color,
    onPointerMove: (Float, Float, Boolean) -> Unit,
    onAbsoluteTap: (Float, Float) -> Unit,
    onAbsoluteMove: (Float, Float) -> Unit,
    onAbsoluteDragStart: (Float, Float) -> Unit,
    onAbsoluteDragEnd: () -> Unit,
    onTrackpadTap: () -> Unit,
    onTrackpadDrag: (Float, Float, Float, Float) -> Unit,
    onRightClick: (Float, Float) -> Unit,
    onMouseScroll: (Int, Int) -> Unit,
    onViewportTransform: (Float, Float, Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier) {
        if (gpuSurface) {
            GpuVideoSurface(
                width = frame.width,
                height = frame.height,
                modifier = Modifier.fillMaxSize(),
                viewportZoom = viewportZoom,
                viewportPanX = viewportPanX,
                viewportPanY = viewportPanY,
            )
        }
        if (imageBitmap != null) {
            VideoFrameCanvas(
                bitmap = imageBitmap,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                smoothScaling = smoothScaling,
                viewportZoom = viewportZoom,
                viewportPanX = viewportPanX,
                viewportPanY = viewportPanY,
                collaboratorCursors = collaboratorCursors,
                remoteInputEnabled = remoteInputEnabled,
                pointerMode = pointerMode,
                trackpadCursorX = trackpadCursorX,
                trackpadCursorY = trackpadCursorY,
                collaborationPointerEnabled = collaborationPointerEnabled,
                cursorColor = cursorColor,
                trackpadCursorColor = trackpadCursorColor,
                onPointerMove = onPointerMove,
                onAbsoluteTap = onAbsoluteTap,
                onAbsoluteMove = onAbsoluteMove,
                onAbsoluteDragStart = onAbsoluteDragStart,
                onAbsoluteDragEnd = onAbsoluteDragEnd,
                onTrackpadTap = onTrackpadTap,
                onTrackpadDrag = onTrackpadDrag,
                onRightClick = onRightClick,
                onMouseScroll = onMouseScroll,
                onViewportTransform = onViewportTransform,
                modifier = Modifier.fillMaxSize(),
            )
        } else if (gpuSurface) {
            VideoFrameCanvas(
                bitmap = null,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                smoothScaling = smoothScaling,
                viewportZoom = viewportZoom,
                viewportPanX = viewportPanX,
                viewportPanY = viewportPanY,
                collaboratorCursors = collaboratorCursors,
                remoteInputEnabled = remoteInputEnabled,
                pointerMode = pointerMode,
                trackpadCursorX = trackpadCursorX,
                trackpadCursorY = trackpadCursorY,
                collaborationPointerEnabled = collaborationPointerEnabled,
                cursorColor = cursorColor,
                trackpadCursorColor = trackpadCursorColor,
                onPointerMove = onPointerMove,
                onAbsoluteTap = onAbsoluteTap,
                onAbsoluteMove = onAbsoluteMove,
                onAbsoluteDragStart = onAbsoluteDragStart,
                onAbsoluteDragEnd = onAbsoluteDragEnd,
                onTrackpadTap = onTrackpadTap,
                onTrackpadDrag = onTrackpadDrag,
                onRightClick = onRightClick,
                onMouseScroll = onMouseScroll,
                onViewportTransform = onViewportTransform,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
private fun VideoFrameCanvas(
    bitmap: ImageBitmap?,
    frameWidth: Int,
    frameHeight: Int,
    smoothScaling: Boolean = true,
    viewportZoom: Float = 1f,
    viewportPanX: Float = 0f,
    viewportPanY: Float = 0f,
    collaboratorCursors: List<CollaboratorCursor> = emptyList(),
    remoteInputEnabled: Boolean,
    pointerMode: RemotePointerMode,
    trackpadCursorX: Float,
    trackpadCursorY: Float,
    collaborationPointerEnabled: Boolean,
    cursorColor: androidx.compose.ui.graphics.Color,
    trackpadCursorColor: androidx.compose.ui.graphics.Color,
    onPointerMove: (Float, Float, Boolean) -> Unit = { _, _, _ -> },
    onAbsoluteTap: (Float, Float) -> Unit = { _, _ -> },
    onAbsoluteMove: (Float, Float) -> Unit = { _, _ -> },
    onAbsoluteDragStart: (Float, Float) -> Unit = { _, _ -> },
    onAbsoluteDragEnd: () -> Unit = {},
    onTrackpadTap: () -> Unit = {},
    onTrackpadDrag: (Float, Float, Float, Float) -> Unit = { _, _, _, _ -> },
    onRightClick: (Float, Float) -> Unit = { _, _ -> },
    onMouseScroll: (Int, Int) -> Unit = { _, _ -> },
    onViewportTransform: (Float, Float, Float) -> Unit = { _, _, _ -> },
    modifier: Modifier = Modifier,
) {
    var zoomState by remember { mutableStateOf(viewportZoom) }
    var panXState by remember { mutableStateOf(viewportPanX) }
    var panYState by remember { mutableStateOf(viewportPanY) }
    LaunchedEffect(viewportZoom, viewportPanX, viewportPanY) {
        zoomState = viewportZoom
        panXState = viewportPanX
        panYState = viewportPanY
    }

    Canvas(
        modifier = modifier
            .pointerInput(
                frameWidth,
                frameHeight,
                remoteInputEnabled,
                collaborationPointerEnabled,
                pointerMode,
                supportsTabletViewportGestures,
            ) {
                if (supportsTabletViewportGestures && remoteInputEnabled) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        val nextZoom = (zoomState * zoom).coerceIn(1f, 4f)
                        val nextPanX = if (nextZoom > 1f) panXState + pan.x else 0f
                        val nextPanY = if (nextZoom > 1f) panYState + pan.y else 0f
                        zoomState = nextZoom
                        panXState = nextPanX
                        panYState = nextPanY
                        onViewportTransform(nextZoom, nextPanX, nextPanY)
                    }
                }
            }
            .pointerInput(
            frameWidth,
            frameHeight,
            remoteInputEnabled,
            collaborationPointerEnabled,
            pointerMode,
        ) {
            if (!remoteInputEnabled && !collaborationPointerEnabled) return@pointerInput

            val canvasSize = { androidx.compose.ui.geometry.Size(size.width.toFloat(), size.height.toFloat()) }
            val canvasWidth = size.width.toFloat()
            val canvasHeight = size.height.toFloat()

            when {
                remoteInputEnabled && pointerMode == RemotePointerMode.ABSOLUTE -> {
                    detectTapGestures(
                        onLongPress = { offset ->
                            val (x, y) = mapToFrame(offset.x, offset.y, canvasSize(), frameWidth, frameHeight)
                            onRightClick(x, y)
                        },
                    ) { offset ->
                        val (x, y) = mapToFrame(offset.x, offset.y, canvasSize(), frameWidth, frameHeight)
                        onAbsoluteTap(x, y)
                    }
                    detectDragGestures(
                        onDragStart = { offset ->
                            val (x, y) = mapToFrame(offset.x, offset.y, canvasSize(), frameWidth, frameHeight)
                            if (collaborationPointerEnabled) onPointerMove(x, y, true)
                            onAbsoluteDragStart(x, y)
                        },
                        onDrag = { change, _ ->
                            change.consume()
                            val (x, y) = mapToFrame(
                                change.position.x,
                                change.position.y,
                                canvasSize(),
                                frameWidth,
                                frameHeight,
                            )
                            if (collaborationPointerEnabled) onPointerMove(x, y, true)
                            onAbsoluteMove(x, y)
                        },
                        onDragEnd = {
                            onAbsoluteDragEnd()
                            if (collaborationPointerEnabled) onPointerMove(0f, 0f, false)
                        },
                    )
                }
                remoteInputEnabled && pointerMode == RemotePointerMode.TRACKPAD -> {
                    detectTapGestures(
                        onLongPress = { offset ->
                            val (x, y) = mapToFrame(offset.x, offset.y, canvasSize(), frameWidth, frameHeight)
                            onRightClick(x, y)
                        },
                        onTap = { onTrackpadTap() },
                    )
                    detectDragGestures(
                        onDragStart = { offset ->
                            val (x, y) = mapToFrame(offset.x, offset.y, canvasSize(), frameWidth, frameHeight)
                            if (collaborationPointerEnabled) onPointerMove(x, y, true)
                        },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            if (supportsTabletViewportGestures) {
                                val scrollY = (-dragAmount.y / 4f).roundToInt()
                                val scrollX = (dragAmount.x / 4f).roundToInt()
                                if (scrollX != 0 || scrollY != 0) {
                                    onMouseScroll(scrollX, scrollY)
                                }
                            } else {
                                onTrackpadDrag(dragAmount.x, dragAmount.y, canvasWidth, canvasHeight)
                            }
                            if (collaborationPointerEnabled) {
                                val (x, y) = mapToFrame(
                                    change.position.x,
                                    change.position.y,
                                    canvasSize(),
                                    frameWidth,
                                    frameHeight,
                                )
                                onPointerMove(x, y, true)
                            }
                        },
                        onDragEnd = {
                            if (collaborationPointerEnabled) onPointerMove(0f, 0f, false)
                        },
                    )
                }
                collaborationPointerEnabled -> {
                    detectDragGestures(
                        onDragStart = { offset ->
                            val (x, y) = mapToFrame(offset.x, offset.y, canvasSize(), frameWidth, frameHeight)
                            onPointerMove(x, y, true)
                        },
                        onDrag = { change, _ ->
                            change.consume()
                            val (x, y) = mapToFrame(
                                change.position.x,
                                change.position.y,
                                canvasSize(),
                                frameWidth,
                                frameHeight,
                            )
                            onPointerMove(x, y, true)
                        },
                        onDragEnd = { onPointerMove(0f, 0f, false) },
                    )
                }
            }
        },
    ) {
        val scale = minOf(size.width / frameWidth, size.height / frameHeight)
        val drawWidth = frameWidth * scale
        val drawHeight = frameHeight * scale
        val offsetX = (size.width - drawWidth) / 2f
        val offsetY = (size.height - drawHeight) / 2f
        bitmap?.let { image ->
            drawImage(
                image = image,
                dstOffset = IntOffset(offsetX.roundToInt(), offsetY.roundToInt()),
                dstSize = IntSize(drawWidth.roundToInt(), drawHeight.roundToInt()),
                filterQuality = if (smoothScaling) FilterQuality.High else FilterQuality.None,
            )
        }
        if (remoteInputEnabled && pointerMode == RemotePointerMode.TRACKPAD) {
            val cx = offsetX + trackpadCursorX * drawWidth
            val cy = offsetY + trackpadCursorY * drawHeight
            drawCircle(
                color = trackpadCursorColor.copy(alpha = 0.35f),
                radius = 16f,
                center = androidx.compose.ui.geometry.Offset(cx, cy),
            )
            drawCircle(
                color = trackpadCursorColor,
                radius = 8f,
                center = androidx.compose.ui.geometry.Offset(cx, cy),
            )
            drawCircle(
                color = androidx.compose.ui.graphics.Color.White,
                radius = 3f,
                center = androidx.compose.ui.geometry.Offset(cx, cy),
            )
        }
        collaboratorCursors.filter { it.active }.forEach { cursor ->
            val cx = offsetX + cursor.x * drawWidth
            val cy = offsetY + cursor.y * drawHeight
            drawCircle(
                color = cursorColor,
                radius = 9f,
                center = androidx.compose.ui.geometry.Offset(cx, cy),
            )
            drawCircle(
                color = androidx.compose.ui.graphics.Color.White,
                radius = 3f,
                center = androidx.compose.ui.geometry.Offset(cx, cy),
            )
        }
    }
}

// sessionStatusLabel / connectingMessage / mapToFrame live in SessionScreenHelpers.kt
/**
 * Compact permission-profile + annotation controls shown on the session screen.
 * Fine-grained toggles are disabled while watch-only is active (the watch-only
 * preset owns input/file/clipboard). Annotations are always allowed.
 */
@Composable
private fun SessionPermissionControls(
    permissions: SessionPermissions,
    annotationMode: Boolean,
    onToggleAnnotation: () -> Unit,
    onClearAnnotation: () -> Unit,
    onUpdatePermission: ((SessionPermissions) -> SessionPermissions) -> Unit,
) {
    val watchOnly = permissions.watchOnly
    Surface(
        tonalElevation = 3.dp,
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                FilledTonalButton(onClick = onToggleAnnotation) {
                    Text(if (annotationMode) "Done drawing" else "Annotate")
                }
                if (annotationMode) {
                    TextButton(onClick = onClearAnnotation) { Text("Clear") }
                }
                Spacer(modifier = Modifier.weight(1f))
                Text("Permissions", style = MaterialTheme.typography.labelLarge)
            }
            Spacer(modifier = Modifier.height(8.dp))
            PermissionSwitchRow("Allow input", permissions.canInput, enabled = !watchOnly) {
                onUpdatePermission { it.copy(canInput = !it.canInput) }
            }
            PermissionSwitchRow("Allow file transfer", permissions.canFileTransfer, enabled = !watchOnly) {
                onUpdatePermission { it.copy(canFileTransfer = !it.canFileTransfer) }
            }
            PermissionSwitchRow("Allow clipboard", permissions.canClipboard, enabled = !watchOnly) {
                onUpdatePermission { it.copy(canClipboard = !it.canClipboard) }
            }
            PermissionSwitchRow("Allow chat", permissions.canChat, enabled = !watchOnly) {
                onUpdatePermission { it.copy(canChat = !it.canChat) }
            }
        }
    }
}

@Composable
private fun PermissionSwitchRow(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SessionChatSheet(
    visible: Boolean,
    messages: List<ChatMessage>,
    onSend: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    if (!visible) return
    val sheetState = rememberModalBottomSheetState()
    var draft by remember { mutableStateOf("") }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
                .heightIn(min = 240.dp, max = 440.dp),
        ) {
            Text("Chat", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(8.dp))
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(messages) { message -> ChatBubble(message) }
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("Message") },
                    singleLine = true,
                )
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = {
                        onSend(draft)
                        draft = ""
                    },
                    enabled = draft.isNotBlank(),
                ) {
                    Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = "Send")
                }
            }
        }
    }
}

@Composable
private fun ChatBubble(message: ChatMessage) {
    val align = if (message.fromHost) Alignment.Start else Alignment.End
    val container = if (message.fromHost) {
        MaterialTheme.colorScheme.surfaceVariant
    } else {
        MaterialTheme.colorScheme.primary
    }
    val onContainer = if (message.fromHost) {
        MaterialTheme.colorScheme.onSurfaceVariant
    } else {
        MaterialTheme.colorScheme.onPrimary
    }
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = align,
    ) {
        Surface(color = container, shape = MaterialTheme.shapes.medium) {
            Text(
                text = message.text,
                color = onContainer,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SessionTunnelSheet(
    visible: Boolean,
    tunnels: List<String>,
    onOpen: (Int) -> Unit,
    onClose: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    if (!visible) return
    val sheetState = rememberModalBottomSheetState()
    var port by remember { mutableStateOf("") }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Text("Tunnels", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Open a SOCKS5 proxy on 127.0.0.1 routed to the remote host.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = port,
                    onValueChange = { s -> port = s.filter { it.isDigit() }.take(5) },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("Local port") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = { port.toIntOrNull()?.let(onOpen) },
                    enabled = port.toIntOrNull()?.let { it in 1..65535 } == true,
                ) { Text("Open") }
            }
            Spacer(Modifier.height(12.dp))
            if (tunnels.isEmpty()) {
                Text("No active tunnels", color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                tunnels.forEach { id ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(id, modifier = Modifier.weight(1f))
                        TextButton(onClick = { onClose(id) }) { Text("Close") }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}