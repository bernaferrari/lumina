package com.luminaflex.ui.components.session

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.luminaflex.engine.protocol.*
import com.luminaflex.engine.sunshine.*
import com.luminaflex.ui.render.SunshineVideoSurface
import com.luminaflex.ui.res.*
import org.jetbrains.compose.resources.stringResource

internal enum class CompanionRemoteLayout {
    STACKED,
    SPLIT,
}

/** Keep a roomy landscape surface from making the video compete with its dock. */
internal fun companionRemoteLayout(width: Dp, height: Dp): CompanionRemoteLayout =
    if (width >= 640.dp && height >= 360.dp) CompanionRemoteLayout.SPLIT else CompanionRemoteLayout.STACKED

/**
 * Measure the video and controls as siblings while keeping one composition slot
 * for the native video host. Breakpoint changes move that host; they do not
 * move the AndroidView/iOS presenter itself between different Row/Column call
 * sites, so a resize does not implicitly replace the streaming session.
 */
@Composable
private fun CompanionRemoteSurfaceLayout(
    layout: CompanionRemoteLayout,
    videoWanted: Boolean,
    video: @Composable () -> Unit,
    panel: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    Layout(
        modifier = modifier,
        content = {
            Box(Modifier.layoutId("video")) {
                if (videoWanted) video()
            }
            Box(Modifier.layoutId("panel")) { panel() }
        },
    ) { measurables, constraints ->
        val videoMeasurable = measurables.first { it.layoutId == "video" }
        val panelMeasurable = measurables.first { it.layoutId == "panel" }
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val spacing = 8.dp.roundToPx()

        if (layout == CompanionRemoteLayout.SPLIT) {
            val panelMaxWidth = minOf(width, 360.dp.roundToPx())
            val panelMinWidth = minOf(panelMaxWidth, 288.dp.roundToPx())
            val panelPlaceable = panelMeasurable.measure(
                constraints.copy(
                    minWidth = panelMinWidth,
                    maxWidth = panelMaxWidth,
                    minHeight = height,
                ),
            )
            val videoWidth = (width - panelPlaceable.width - spacing).coerceAtLeast(0)
            val videoPlaceable = videoMeasurable.measure(
                constraints.copy(
                    minWidth = videoWidth,
                    maxWidth = videoWidth,
                    minHeight = height,
                    maxHeight = height,
                ),
            )
            layout(width, height) {
                videoPlaceable.placeRelative(0, 0)
                panelPlaceable.placeRelative(videoWidth + spacing, 0)
            }
        } else {
            val panelPlaceable = panelMeasurable.measure(
                constraints.copy(minWidth = 0, minHeight = 0),
            )
            val videoHeight = (height - panelPlaceable.height - spacing).coerceAtLeast(0)
            val videoPlaceable = videoMeasurable.measure(
                constraints.copy(
                    minWidth = width,
                    maxWidth = width,
                    minHeight = videoHeight,
                    maxHeight = videoHeight,
                ),
            )
            layout(width, height) {
                videoPlaceable.placeRelative(0, 0)
                panelPlaceable.placeRelative(0, videoHeight + spacing)
            }
        }
    }
}

/** One persistent video surface. Tools open above it without detaching the decoder. */
@Composable
internal fun CompanionLiveRemote(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    invoke: (DesktopCompanionAction) -> Unit,
    controller: SunshineStreamController?,
    stream: SunshineStreamState,
    videoWanted: Boolean,
    paired: Boolean,
    pairing: Boolean,
    pairingPin: String?,
    host: String?,
    error: String?,
    onRetry: () -> Unit,
    onPair: () -> Unit,
    onCancelPair: () -> Unit,
    mode: SunshinePointerMode,
    fitRequest: Int,
    unavailableReason: String? = null,
    onOverview: () -> Unit = {},
    modifier: Modifier = Modifier,
    hideWindowStrip: Boolean = false,
    interactionsBlocked: Boolean = false,
    immersive: Boolean = false,
    onExitImmersive: () -> Unit = {},
    onEnterImmersive: () -> Unit = {},
    videoSurface: (@Composable () -> Unit)? = null,
    onEnableVideo: () -> Unit = onRetry,
) {
    var controlsExpanded by rememberSaveable { mutableStateOf(true) }
    var transform by remember(controller) { mutableStateOf(SunshineViewportTransform()) }
    var viewport by remember { mutableStateOf(Size.Zero) }
    var keyboard by remember { mutableStateOf(false) }
    val keyboardDrafts = remember(host, snapshot.generation) { mutableStateMapOf<String, String>() }
    val keyboardTarget = snapshot.windows.firstOrNull { it.focused }?.address ?: "desktop"
    val keyboardDraft = keyboardDrafts[keyboardTarget].orEmpty()
    var pairingDialog by remember { mutableStateOf(false) }
    LaunchedEffect(immersive) {
        controlsExpanded = !immersive
        keyboard = false
    }
    val colors = MaterialTheme.colorScheme
    val live = controller != null && stream.phase == SunshineStreamPhase.STREAMING
    val keyboardGate = streamKeyboardGate(
        sessionInputEnabled = enabled && !interactionsBlocked,
        controllerAvailable = controller != null,
        streamLive = live,
        videoWanted = videoWanted,
        unavailableReason = unavailableReason,
    )
    val inputEnabled = keyboardGate.enabled
    val keyboardStateDescription = streamKeyboardStateDescription(keyboardGate)
    val videoSize = Size(stream.width.takeIf { it > 0 }?.toFloat() ?: 1280f, stream.height.takeIf { it > 0 }?.toFloat() ?: 720f)
    val focused = snapshot.windows.firstOrNull { it.focused }
    val workspace = snapshot.workspaces.firstOrNull { it.active }
    LaunchedEffect(fitRequest) { transform = SunshineViewportTransform() }
    LaunchedEffect(viewport, videoSize) {
        transform =
            transform.copy(pan = SunshineViewportMath.clampPan(viewport, videoSize, transform.zoom, transform.pan))
    }
    LaunchedEffect(paired) { if (paired) pairingDialog = false }
    LaunchedEffect(keyboardGate.enabled, videoWanted) {
        if (!keyboardGate.enabled) {
            keyboard = false
        }
    }

    BoxWithConstraints(
        modifier.onPreviewKeyEvent { event ->
            if (keyboard && event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                keyboard = false
                true
            } else {
                false
            }
        }.fillMaxSize().then(if (keyboard) Modifier.imePadding() else Modifier),
    ) {
        val video: @Composable (Modifier) -> Unit = { videoModifier ->
            Box(
                videoModifier.padding(if (immersive) 0.dp else 12.dp).clip(RoundedCornerShape(2.dp))
                    .border(1.dp, colors.outlineVariant).background(androidx.compose.ui.graphics.Color(0xFF0C1118))
                    .onSizeChanged { viewport = Size(it.width.toFloat(), it.height.toFloat()) }
                    .semantics {
                        contentDescription = "Remote desktop video"
                        if (!inputEnabled) {
                            stateDescription = unavailableReason ?: when {
                                !videoWanted -> "Video is turned off."
                                !live -> "Live video is not streaming."
                                else -> "Desktop input is disabled."
                            }
                        }
                    }
                    .then(
                        if (inputEnabled) {
                            Modifier.sunshineGestures(mode, viewport, videoSize, transform, {
                                transform = it
                            }, { controller?.sendInput(it.toSunshineInput()) })
                        } else {
                            Modifier
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                // Keep the native view attached through connecting/failure; no still-image fallback.
                if (controller != null) {
                    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        val ratio = videoSize.width / videoSize.height
                        val width = minOf(maxWidth, maxHeight * ratio)
                        SunshineVideoSurface(
                            controller,
                            Modifier.size(width, width / ratio),
                            transform.zoom,
                            transform.pan.x,
                            transform.pan.y,
                            videoSize.width.toInt(),
                            videoSize.height.toInt(),
                        )
                    }
                }
                videoSurface?.invoke()
                if (!live && videoSurface == null) {
                    Surface(color = colors.background.copy(alpha = .94f), modifier = Modifier.fillMaxSize()) {
                        Column(
                            Modifier.fillMaxSize().padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                        ) {
                            val failure = error ?: stream.error
                            when {
                                !videoWanted -> {
                                    Icon(Icons.Rounded.DesktopWindows, null, Modifier.size(28.dp))
                                    Text("Video is off", style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        "You can still switch windows and use desktop actions.",
                                        style = MaterialTheme.typography.bodySmall,
                                        textAlign = TextAlign.Center,
                                    )
                                    TextButton(onClick = onEnableVideo) { Text("Turn on video") }
                                }
                                pairing -> {
                                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                                    Text("Waiting for pairing…")
                                }
                                failure != null || stream.phase == SunshineStreamPhase.FAILED -> {
                                    Icon(Icons.Rounded.WifiOff, null, Modifier.size(28.dp))
                                    Text("Video interrupted", style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                                    Text(
                                        failure ?: "The stream stopped.",
                                        modifier = Modifier.widthIn(max = 300.dp),
                                        style = MaterialTheme.typography.bodyMedium,
                                        textAlign = TextAlign.Center,
                                        color = colors.onSurfaceVariant,
                                    )
                                    if (paired) {
                                        TextButton(onClick = onRetry) { Text("Retry") }
                                    } else {
                                        Button(onClick = { pairingDialog = true }) { Text(stringResource(Res.string.ux_screen_setup)) }
                                    }
                                }
                                !paired -> {
                                    Icon(Icons.Rounded.ScreenShare, null, Modifier.size(28.dp))
                                    Text(stringResource(Res.string.ux_screen_setup), style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        stringResource(Res.string.ux_screen_setup_body),
                                        style = MaterialTheme.typography.bodyMedium,
                                        textAlign = TextAlign.Center,
                                    )
                                    Button(onClick = { pairingDialog = true }) { Text(stringResource(Res.string.ux_screen_setup)) }
                                }
                                else -> {
                                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                                    Text("Connecting video…", style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                    }
                }
                if (!controlsExpanded && !keyboard) {
                    Surface(
                        onClick = { keyboard = true },
                        enabled = keyboardGate.enabled,
                        shape = RoundedCornerShape(8.dp),
                        color = colors.surface.copy(alpha = .94f),
                        border = BorderStroke(1.dp, colors.outlineVariant),
                        modifier = Modifier.align(Alignment.BottomStart).padding(12.dp).size(48.dp).semantics {
                            if (!keyboardGate.enabled) stateDescription = keyboardStateDescription
                        },
                    ) { Box(contentAlignment = Alignment.Center) { Icon(Icons.Rounded.Keyboard, "Keyboard", Modifier.size(22.dp)) } }
                    Surface(
                        onClick = {
                            controlsExpanded = true
                            if (immersive) onExitImmersive()
                        },
                        shape = RoundedCornerShape(8.dp),
                        color = colors.surface.copy(alpha = .94f),
                        border = BorderStroke(1.dp, colors.outlineVariant),
                        modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp).size(48.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                if (immersive) Icons.Rounded.FullscreenExit else Icons.Rounded.KeyboardArrowUp,
                                if (immersive) "Exit full screen" else "Show window controls",
                                Modifier.size(22.dp),
                            )
                        }
                    }
                }
            }
        }
        val dock: @Composable (Modifier) -> Unit = { dockModifier ->
            Column(dockModifier, horizontalAlignment = Alignment.CenterHorizontally) {
                AnimatedVisibility(
                    visible = controlsExpanded && !keyboard && !hideWindowStrip,
                    enter = expandVertically(tween(220), expandFrom = Alignment.Bottom) + fadeIn(tween(160)),
                    exit = shrinkVertically(tween(180), shrinkTowards = Alignment.Bottom) + fadeOut(tween(120)),
                ) {
                    Column {
                        CompanionWindowCarousel(snapshot, enabled, invoke, unavailableReason, onOverview)
                    }
                }
                Row(
                    Modifier.widthIn(max = 550.dp).fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)
                        .border(1.dp, colors.outlineVariant, RoundedCornerShape(3.dp)).background(colors.surface).heightIn(min = 48.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onOverview, modifier = Modifier.heightIn(min = 48.dp)) {
                        Icon(Icons.Rounded.Dashboard, "Windows", Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Windows", color = colors.onSurface)
                    }
                    TextButton(onClick = onEnterImmersive, modifier = Modifier.heightIn(min = 48.dp)) {
                        Icon(Icons.Rounded.Fullscreen, null, Modifier.size(18.dp), tint = colors.onSurface)
                        Spacer(Modifier.width(6.dp))
                        Text("Full screen", color = colors.onSurface)
                    }
                    TextButton(
                        onClick = { keyboard = true },
                        enabled = keyboardGate.enabled,
                        modifier = Modifier.semantics {
                            if (!keyboardGate.enabled) stateDescription = keyboardStateDescription
                        },
                    ) {
                        Icon(Icons.Rounded.Keyboard, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Keyboard", color = if (keyboardGate.enabled) colors.onSurface else colors.onSurface.copy(alpha = .4f))
                    }
                }
            }
        }
        val keyboardPanel: @Composable () -> Unit = {
            CompanionStreamKeyboard(
                visible = streamKeyboardVisibility(keyboard, keyboardGate),
                draft = keyboardDraft,
                onDraftChange = {
                    if (keyboardDrafts.size >= 32 && keyboardTarget !in keyboardDrafts) keyboardDrafts.remove(keyboardDrafts.keys.first())
                    keyboardDrafts[keyboardTarget] = it
                },
                onPaste = if (keyboardGate.enabled &&
                    "paste_text" in snapshot.capabilities
                ) {
                    { text -> invoke(DesktopCompanionAction("paste_text", text)) }
                } else {
                    null
                },
                onDismiss = { keyboard = false },
                onInput = { controller?.sendInput(it) },
                onChord = { controller?.sendInputs(it) },
                targetKey = Pair(snapshot.generation, keyboardTarget),
            )
        }
        val layout = if (keyboard) companionRemoteLayout(maxWidth, maxHeight) else CompanionRemoteLayout.STACKED
        val panel: @Composable () -> Unit = {
            if (layout == CompanionRemoteLayout.SPLIT) {
                Row(
                    Modifier.widthIn(min = 288.dp, max = 360.dp).fillMaxHeight(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    VerticalDivider(color = colors.onSurface.copy(alpha = 0.10f))
                    Column(
                        Modifier.weight(1f).fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        keyboardPanel()
                        if ((!keyboard || !keyboardGate.enabled) && controlsExpanded) {
                            dock(Modifier.fillMaxWidth().weight(1f))
                        }
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    keyboardPanel()
                    if ((!keyboard || !keyboardGate.enabled) && controlsExpanded) {
                        dock(Modifier.fillMaxWidth())
                    }
                }
            }
        }
        CompanionRemoteSurfaceLayout(
            layout = layout,
            videoWanted = true,
            video = { video(Modifier.fillMaxSize()) },
            panel = panel,
            modifier = Modifier.fillMaxSize(),
        )
    }
    if (pairingDialog) {
        AlertDialog(
            onDismissRequest = { if (!pairing) pairingDialog = false },
            title = { Text(stringResource(Res.string.ux_screen_setup)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(Res.string.ux_screen_pair_body, host ?: "your computer"))
                    pairingPin?.let { Text(it, style = MaterialTheme.typography.displaySmall) }
                    error?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = {
                TextButton(onClick = onPair, enabled = !pairing && pairingPin == null) {
                    Text(stringResource(if (pairing) Res.string.ux_pairing_busy else Res.string.ux_start_pairing))
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    onCancelPair()
                    pairingDialog = false
                }) { Text("Cancel") }
            },
        )
    }
}
