package com.luminaflex.ui.components.session

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.CompanionDeckLayout
import com.luminaflex.domain.model.CompanionFavorite
import com.luminaflex.domain.model.SessionDiagnosticReport
import com.luminaflex.engine.protocol.*
import com.luminaflex.engine.sunshine.SunshineStreamController
import com.luminaflex.engine.sunshine.SunshineStreamState
import com.luminaflex.ui.res.*
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource
import kotlin.math.max
import kotlin.math.pow

/** A touch-sized companion to Omarchy's framed windows and command menu. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SessionControlDeck(
    visible: Boolean,
    snapshot: DesktopCompanionSnapshot?,
    loading: Boolean,
    errorMessage: String?,
    watchOnly: Boolean,
    onRefresh: () -> Unit,
    onReconnect: () -> Unit = onRefresh,
    onDismiss: () -> Unit,
    onInvokeAction: (DesktopCompanionAction) -> Unit,
    onPreview: () -> Unit = {},
    preview: DesktopCompanionPreview? = null,
    previewLoading: Boolean = false,
    previewError: String? = null,
    sunshineController: SunshineStreamController? = null,
    sunshineState: SunshineStreamState = SunshineStreamState(),
    sunshineVideoEnabled: Boolean = true,
    onSunshineVideoEnabledChange: (Boolean) -> Unit = {},
    sunshineIdentityAvailable: Boolean = false,
    sunshinePairing: Boolean = false,
    sunshinePairingPin: String? = null,
    sunshineHost: String? = null,
    sunshineError: String? = null,
    onProbeSunshine: () -> Unit = {},
    onBeginSunshinePairing: () -> Unit = {},
    onCancelSunshinePairing: () -> Unit = {},
    onStartSunshine: () -> Unit = {},
    onStopSunshine: () -> Unit = {},
    onScreenshot: (Boolean) -> Unit = {},
    screenshotBusy: Boolean = false,
    onSendImage: () -> Unit = {},
    fileTransferEnabled: Boolean = true,
    fileTransferUnavailableReason: String? = null,
    actionStatus: String? = null,
    canUndo: Boolean = false,
    onUndo: () -> Unit = {},
    fullScreen: Boolean = false,
    hostName: String? = null,
    favorites: List<CompanionFavorite> = emptyList(),
    onToggleFavorite: (CompanionFavorite) -> Unit = {},
    onMoveFavorite: (String, Int) -> Unit = { _, _ -> },
    deckLayout: CompanionDeckLayout = CompanionDeckLayout.AUTO,
    onDeckLayoutChange: (CompanionDeckLayout) -> Unit = {},
    diagnosticReport: SessionDiagnosticReport? = null,
    diagnosticsAdvanced: Boolean = false,
    onDiagnosticRetry: (() -> Unit)? = null,
    onDiagnosticReconnect: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    videoSurface: (@Composable () -> Unit)? = null,
) {
    if (!visible) return
    LaunchedEffect(Unit) {
        onRefresh()
        if (fullScreen) onProbeSunshine()
        while (true) {
            delay(2_000)
            onRefresh()
        }
    }
    var pointerMode by rememberSaveable { mutableStateOf(SunshinePointerMode.Trackpad) }
    var fitRequest by remember { mutableIntStateOf(0) }
    var toolPage by rememberSaveable { mutableStateOf<String?>(null) }
    var sidebarShown by rememberSaveable { mutableStateOf(true) }
    val windowPickerState = remember(hostName, snapshot?.generation) { WindowPickerState() }
    val windowChanging = windowPickerState.pendingAddress != null
    val windowUnconfirmed = stringResource(Res.string.fine_unconfirmed)
    val windowUnavailable = stringResource(Res.string.fine_controls_unavailable)
    LaunchedEffect(windowPickerState.pendingAddress) {
        if (windowPickerState.pendingAddress != null) {
            delay(5_000)
            windowPickerState.feedback = windowUnconfirmed
            windowPickerState.pendingAddress = null
        }
    }
    LaunchedEffect(snapshot, watchOnly, errorMessage) {
        val pending = windowPickerState.pendingAddress
        if (pending != null &&
            (
                watchOnly ||
                    errorMessage != null ||
                    snapshot?.supported != true ||
                    snapshot.windows.none { it.address == pending } ||
                    snapshot.windows.any { it.address == pending && it.focused }
                )
        ) {
            if (toolPage == "overview" && snapshot?.windows?.any { it.address == pending && it.focused } == true) toolPage = null
            windowPickerState.feedback =
                if (snapshot?.windows?.any { it.address == pending && it.focused } == true) null else windowUnavailable
            windowPickerState.pendingAddress = null
        }
    }
    var immersive by rememberSaveable { mutableStateOf(false) }
    var workspaceMenu by remember { mutableStateOf(false) }
    val pages = rememberSaveableStateHolder()
    val contentScrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    val theme = companionTheme(snapshot?.theme)
    val fg = theme.foreground
    val accent = theme.accent
    val bg = theme.background
    val scheme = (
        if (companionContrastRatio(bg, Color.White) >
            companionContrastRatio(bg, Color.Black)
        ) {
            darkColorScheme()
        } else {
            lightColorScheme()
        }
        ).copy(
        primary = accent, onPrimary = bg, primaryContainer = bg, onPrimaryContainer = accent,
        secondary = accent, onSecondary = bg, secondaryContainer = bg, onSecondaryContainer = fg,
        tertiary = accent, onTertiary = bg, tertiaryContainer = bg, onTertiaryContainer = fg,
        background = bg, onBackground = fg, surface = bg, onSurface = fg, onSurfaceVariant = fg.copy(alpha = 0.8f),
        surfaceContainerLowest = bg, surfaceContainerLow = bg, surfaceContainer = bg,
        surfaceContainerHigh = bg, surfaceContainerHighest = bg, surfaceTint = accent,
        outline = fg.copy(alpha = 0.45f), outlineVariant = fg.copy(alpha = 0.2f),
        error = fg, onError = bg, errorContainer = bg, onErrorContainer = fg,
    )
    val enabled = snapshot?.supported == true && !watchOnly && errorMessage == null
    val controlsUnavailableReason = companionControlsUnavailableReason(snapshot, watchOnly, errorMessage)
    val screenshotUnavailableReason = when {
        screenshotBusy -> "A screenshot is already being captured."
        sunshineController == null -> "Live video is unavailable."
        !sunshineVideoEnabled -> "Video is turned off."
        sunshineState.phase != com.luminaflex.engine.sunshine.SunshineStreamPhase.STREAMING -> "Live video is not streaming."
        else -> null
    }
    MaterialTheme(colorScheme = scheme, typography = FineControlTypography) {
        Surface(
            modifier.onKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    when {
                        toolPage != null -> {
                            toolPage = null
                            true
                        }
                        immersive -> {
                            immersive = false
                            true
                        }
                        else -> false
                    }
                } else {
                    false
                }
            }.fillMaxWidth().then(if (fullScreen) Modifier.fillMaxHeight() else Modifier.heightIn(min = 420.dp)),
            color = bg,
            contentColor = fg,
        ) {
            BoxWithConstraints {
                val toolHeight = maxHeight
                val wideWindows = maxWidth >= 900.dp && maxHeight >= 480.dp
                val showSidebar = wideWindows && sidebarShown && !immersive && toolPage != "overview" && snapshot?.supported == true
                Box(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize()) {
                        if (!immersive) {
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(Modifier.weight(1f)) {
                                    TextButton(
                                        onClick = { workspaceMenu = true },
                                        colors = ButtonDefaults.textButtonColors(contentColor = fg),
                                        contentPadding = PaddingValues(horizontal = 10.dp),
                                        modifier = Modifier.widthIn(max = 280.dp).heightIn(min = 56.dp),
                                    ) {
                                        Column(Modifier.weight(1f), horizontalAlignment = Alignment.Start) {
                                            Text(
                                                hostName ?: "Computer",
                                                style = MaterialTheme.typography.titleSmall,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                snapshot?.workspaces?.firstOrNull { it.active }?.name?.ifBlank { "Workspace" } ?: "Desktop",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = fg.copy(alpha = .8f),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        Icon(Icons.Rounded.ExpandMore, "Choose workspace", Modifier.size(18.dp))
                                    }
                                    DropdownMenu(workspaceMenu, { workspaceMenu = false }) {
                                        snapshot?.workspaces?.distinctBy { it.id }?.forEach { workspace ->
                                            DropdownMenuItem(
                                                text = { Text(workspace.name.ifBlank { "Workspace ${workspace.id}" }) },
                                                enabled = enabled,
                                                trailingIcon = { if (workspace.active) Icon(Icons.Rounded.Check, null) },
                                                onClick = {
                                                    workspaceMenu = false
                                                    onInvokeAction(
                                                        DesktopCompanionAction("workspace", workspace.id.toString()).scopedTo(snapshot),
                                                    )
                                                },
                                            )
                                        }
                                    }
                                }
                                val connecting = (loading && snapshot == null) ||
                                    (
                                        sunshineVideoEnabled &&
                                            sunshineIdentityAvailable &&
                                            sunshineError == null &&
                                            sunshineState.phase in
                                            listOf(
                                                com.luminaflex.engine.sunshine.SunshineStreamPhase.IDLE,
                                                com.luminaflex.engine.sunshine.SunshineStreamPhase.WAITING_FOR_SURFACE,
                                                com.luminaflex.engine.sunshine.SunshineStreamPhase.CONNECTING,
                                            )
                                        )
                                if (connecting) {
                                    TextButton(onClick = onDismiss) { Text("Cancel") }
                                } else {
                                    IconButton(onClick = { immersive = true }) {
                                        Icon(Icons.Rounded.Fullscreen, "Full screen", Modifier.size(20.dp), tint = fg)
                                    }
                                    var connectionMenu by remember { mutableStateOf(false) }
                                    Box {
                                        IconButton(onClick = { connectionMenu = true }) {
                                            Icon(
                                                Icons.Rounded.MoreHoriz,
                                                stringResource(Res.string.ux_more),
                                                Modifier.size(20.dp),
                                                tint = fg,
                                            )
                                        }
                                        DropdownMenu(connectionMenu, { connectionMenu = false }) {
                                            if (snapshot?.supported == true) {
                                                DropdownMenuItem(text = { Text(stringResource(Res.string.ux_actions)) }, onClick = {
                                                    connectionMenu =
                                                        false
                                                    toolPage = "deck"
                                                })
                                                DropdownMenuItem(text = { Text(stringResource(Res.string.ux_apps_menu)) }, onClick = {
                                                    connectionMenu =
                                                        false
                                                    toolPage = "menu"
                                                })
                                            }
                                            DropdownMenuItem(text = { Text("Full screen") }, onClick = {
                                                connectionMenu = false
                                                immersive = true
                                            })
                                            if (canUndo && enabled) {
                                                DropdownMenuItem(
                                                    text = { Text("Undo") },
                                                    onClick = {
                                                        connectionMenu = false
                                                        onUndo()
                                                    },
                                                )
                                            }
                                            SunshinePointerMode.entries.forEach { mode ->
                                                DropdownMenuItem(
                                                    text = { Text("${mode.name} mode") },
                                                    trailingIcon = { if (pointerMode == mode) Icon(Icons.Rounded.Check, "Selected") },
                                                    onClick = {
                                                        pointerMode = mode
                                                        connectionMenu = false
                                                    },
                                                )
                                            }
                                            DropdownMenuItem(
                                                text = { Text("Fit desktop") },
                                                onClick = {
                                                    fitRequest++
                                                    connectionMenu = false
                                                },
                                            )
                                            if (snapshot != null) {
                                                val focused = snapshot.windows.firstOrNull { it.focused }
                                                listOf(
                                                    "semantic:fullscreen" to "Fullscreen window",
                                                    "semantic:floating" to if (focused?.floating ==
                                                        true
                                                    ) {
                                                        "Tile window"
                                                    } else {
                                                        "Float window"
                                                    },
                                                ).forEach { (id, label) ->
                                                    DropdownMenuItem(
                                                        text = { Text(label) },
                                                        enabled =
                                                        companionQuickAction(snapshot, enabled, id) != null,
                                                        modifier = Modifier.semantics {
                                                            if (companionQuickAction(snapshot, enabled, id) == null &&
                                                                controlsUnavailableReason != null
                                                            ) {
                                                                stateDescription = "Unavailable: $controlsUnavailableReason"
                                                            }
                                                        },
                                                        onClick = {
                                                            connectionMenu = false
                                                            companionQuickAction(snapshot, enabled, id)?.let(onInvokeAction)
                                                        },
                                                    )
                                                }
                                                if (focused != null &&
                                                    "move_window_to_workspace" in snapshot.capabilities
                                                ) {
                                                    snapshot.workspaces.filter {
                                                        it.id > 0 &&
                                                            it.id != focused.workspaceId
                                                    }.forEach { destination ->
                                                        DropdownMenuItem(
                                                            text = { Text("Move to workspace ${destination.id}") },
                                                            enabled = enabled,
                                                            onClick = {
                                                                connectionMenu = false
                                                                companionMoveAction(
                                                                    snapshot,
                                                                    enabled,
                                                                    focused.address,
                                                                    destination.id,
                                                                )?.let(onInvokeAction)
                                                            },
                                                        )
                                                    }
                                                }
                                            }
                                            HorizontalDivider()
                                            val captureEnabled = screenshotUnavailableReason == null
                                            DropdownMenuItem(
                                                text = { Text("Save screenshot") },
                                                enabled = captureEnabled,
                                                modifier = Modifier.semantics {
                                                    screenshotUnavailableReason?.let { stateDescription = "Unavailable: $it" }
                                                },
                                                onClick = {
                                                    connectionMenu = false
                                                    onScreenshot(false)
                                                },
                                            )
                                            DropdownMenuItem(
                                                text = { Text("Copy screenshot") },
                                                enabled = captureEnabled,
                                                modifier = Modifier.semantics {
                                                    screenshotUnavailableReason?.let { stateDescription = "Unavailable: $it" }
                                                },
                                                onClick = {
                                                    connectionMenu = false
                                                    onScreenshot(true)
                                                },
                                            )
                                            val sendImageReason = when {
                                                !fileTransferEnabled -> fileTransferUnavailableReason ?: "File transfer is disabled."
                                                !enabled -> controlsUnavailableReason
                                                else -> null
                                            }
                                            DropdownMenuItem(
                                                text = { Text("Send image…") },
                                                enabled = sendImageReason == null,
                                                modifier = Modifier.semantics {
                                                    sendImageReason?.let { stateDescription = "Unavailable: $it" }
                                                },
                                                onClick = {
                                                    connectionMenu = false
                                                    onSendImage()
                                                },
                                            )
                                            DropdownMenuItem(
                                                text = { Text(if (sunshineVideoEnabled) "Turn video off" else "Turn video on") },
                                                onClick = {
                                                    connectionMenu = false
                                                    onSunshineVideoEnabledChange(!sunshineVideoEnabled)
                                                },
                                            )
                                            DropdownMenuItem(text = { Text("Reconnect") }, onClick = {
                                                connectionMenu = false
                                                onReconnect()
                                            })
                                            DropdownMenuItem(text = { Text("Disconnect") }, onClick = {
                                                connectionMenu = false
                                                onDismiss()
                                            })
                                        }
                                    }
                                }
                            }
                        }
                        if (watchOnly ||
                            errorMessage != null
                        ) {
                            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    if (watchOnly) "View only" else errorMessage ?: "Desktop controls disconnected",
                                    Modifier.weight(1f),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                if (errorMessage != null) TextButton(onClick = onReconnect) { Text("Reconnect") }
                            }
                        }
                        actionStatus?.takeIf { it.isNotBlank() }?.let { status ->
                            Text(
                                status,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 4.dp)
                                    .semantics { liveRegion = LiveRegionMode.Polite },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (status.startsWith("Failed", ignoreCase = true)) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                        diagnosticReport?.let { report ->
                            SessionDiagnosticsPanel(
                                report = report,
                                advanced = diagnosticsAdvanced,
                                onRetry = onDiagnosticRetry,
                                onReconnect = onDiagnosticReconnect,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                        if (snapshot?.supported == true) {
                            Row(Modifier.weight(1f).fillMaxWidth()) {
                                if (showSidebar) {
                                    key("window-sidebar") {
                                        CompanionWindowPicker(
                                            snapshot,
                                            enabled,
                                            onInvokeAction,
                                            compact = true,
                                            state = windowPickerState,
                                            onClose = { sidebarShown = false },
                                            onArrange = { toolPage = "arrange" },
                                            modifier = Modifier.width(260.dp).fillMaxHeight(),
                                        )
                                    }
                                }
                                key("live-remote") {
                                    CompanionLiveRemote(
                                        snapshot, enabled, onInvokeAction, sunshineController, sunshineState,
                                        sunshineVideoEnabled,
                                        sunshineIdentityAvailable,
                                        sunshinePairing,
                                        sunshinePairingPin,
                                        sunshineHost,
                                        sunshineError,
                                        videoSurface = videoSurface,
                                        onEnableVideo = { onSunshineVideoEnabledChange(true) },
                                        onRetry = { if (sunshineIdentityAvailable) onStartSunshine() else onProbeSunshine() },
                                        onPair = onBeginSunshinePairing, onCancelPair = onCancelSunshinePairing,
                                        mode = pointerMode, fitRequest = fitRequest,
                                        unavailableReason = controlsUnavailableReason,
                                        onOverview = { if (wideWindows) sidebarShown = !sidebarShown else toolPage = "overview" },
                                        hideWindowStrip = showSidebar,
                                        immersive = immersive,
                                        onExitImmersive = { immersive = false },
                                        onEnterImmersive = { immersive = true },
                                        interactionsBlocked = toolPage != null || windowChanging,
                                        modifier = Modifier.weight(1f).fillMaxHeight(),
                                    )
                                }
                            }
                        } else {
                            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                Column(
                                    Modifier.padding(24.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    if (loading) CircularProgressIndicator(Modifier.size(24.dp))
                                    Text(
                                        errorMessage ?: snapshot?.message ?: "Connecting to your computer…",
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    if (!loading) TextButton(onClick = onReconnect) { Text("Reconnect") }
                                }
                            }
                        }
                    }
                    // Tools cover the remote but keep its native video surface mounted.
                    if (toolPage == "menu" && snapshot != null) {
                        Surface(Modifier.fillMaxSize(), color = bg) {
                            pages.SaveableStateProvider("menu") {
                                CompanionMenu(
                                    snapshot.menu,
                                    enabled,
                                    fg,
                                    accent,
                                    onInvokeAction,
                                    favorites,
                                    onToggleFavorite,
                                    operation = snapshot.operation,
                                    onDismiss = {
                                        toolPage = null
                                    },
                                )
                            }
                        }
                    }
                    if (toolPage == "overview" && snapshot != null) {
                        Surface(Modifier.fillMaxSize(), color = bg) {
                            pages.SaveableStateProvider("windows") {
                                CompanionWindowPicker(
                                    snapshot,
                                    enabled,
                                    onInvokeAction,
                                    state = windowPickerState,
                                    onClose = { toolPage = null },
                                    onFocused = { toolPage = null },
                                    onArrange = { toolPage = "arrange" },
                                )
                            }
                        }
                    }
                    if (toolPage == "arrange" && snapshot != null) {
                        Surface(Modifier.fillMaxSize(), color = bg) {
                            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Text("Arrange windows", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                                    TextButton(onClick = { toolPage = "overview" }) { Text("Back") }
                                }
                                CompanionWindowOverview(snapshot, enabled, onInvokeAction)
                            }
                        }
                    }
                    if (toolPage == "deck" && snapshot != null) {
                        ModalBottomSheet(
                            onDismissRequest = { toolPage = null },
                            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                            containerColor = bg,
                            contentColor = fg,
                        ) {
                            Column(
                                Modifier.fillMaxWidth().heightIn(
                                    max = toolHeight * .8f,
                                ).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 16.dp),
                            ) {
                                pages.SaveableStateProvider("deck") {
                                    CompanionActionDeck(
                                        snapshot, favorites, enabled, onInvokeAction, onToggleFavorite, onMoveFavorite,
                                        layout = deckLayout, onLayoutChange = onDeckLayoutChange,
                                        compactHeight = toolHeight * .8f - 64.dp, onDismiss = { toolPage = null },
                                        unavailableReason = companionControlsUnavailableReason(snapshot, watchOnly, errorMessage),
                                        onRetry = if (errorMessage != null && !watchOnly) onRefresh else null,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun companionControlsUnavailableReason(snapshot: DesktopCompanionSnapshot?, watchOnly: Boolean, errorMessage: String?): String? =
    when {
        watchOnly -> "View-only mode. Desktop actions are disabled."
        errorMessage != null -> "Couldn’t update desktop controls. Try again."
        snapshot == null -> "Connecting to your computer…"
        !snapshot.supported -> "Desktop controls aren’t supported on this computer."
        else -> null
    }

@Composable
internal fun CompanionSection(title: String, trailing: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.outlineVariant)
        trailing()
    }
}

internal data class CompanionThemeColors(val background: Color, val foreground: Color, val accent: Color)

internal fun companionTheme(theme: DesktopCompanionTheme?): CompanionThemeColors {
    val fallback = CompanionThemeColors(
        background = MaterialThemeFallback.background,
        foreground = MaterialThemeFallback.foreground,
        accent = MaterialThemeFallback.accent,
    )
    if (theme == null) return fallback
    val background = parseHexColor(theme.background) ?: return fallback
    val foreground = parseHexColor(theme.foreground) ?: return fallback
    val accent = parseHexColor(theme.accent) ?: return fallback
    if (companionContrastRatio(background, foreground) < 4.5f) return fallback
    val readableAccent = (0..10).asSequence().map { step ->
        androidx.compose.ui.graphics.lerp(accent, foreground, step / 10f)
    }.first { companionContrastRatio(background, it) >= 4.5f }
    return CompanionThemeColors(background, foreground, readableAccent)
}

private object MaterialThemeFallback {
    val background = Color(0xFF181C17)
    val foreground = Color(0xFFE6E8DB)
    val accent = Color(0xFFBBC986)
}

private fun parseHexColor(value: String): Color? {
    val normalized = value.trim().removePrefix("#")
    if (normalized.length != 6 && normalized.length != 8) return null
    val parsed = normalized.toLongOrNull(16) ?: return null
    val argb = if (normalized.length == 6) (0xFF000000L or parsed) else parsed
    return Color(argb.toInt())
}

/** Returns the destination workspace after a committed horizontal swipe. */
internal fun companionWorkspaceTargetIndex(activeIndex: Int?, dragDistance: Float, workspaceCount: Int, thresholdPx: Float = 48f): Int? {
    if (activeIndex == null || workspaceCount == 0 || kotlin.math.abs(dragDistance) < thresholdPx) return null
    val active = activeIndex.coerceIn(0, workspaceCount - 1)
    return (active + if (dragDistance < 0f) 1 else -1).coerceIn(0, workspaceCount - 1)
}

internal fun companionContrastRatio(first: Color, second: Color): Float {
    fun channel(value: Float): Float = if (value <= 0.04045f) value / 12.92f else ((value + 0.055f) / 1.055f).pow(2.4f)
    fun luminance(color: Color): Float = 0.2126f * channel(color.red) + 0.7152f * channel(color.green) + 0.0722f * channel(color.blue)
    val light = max(luminance(first), luminance(second))
    val dark = minOf(luminance(first), luminance(second))
    return (light + 0.05f) / (dark + 0.05f)
}
