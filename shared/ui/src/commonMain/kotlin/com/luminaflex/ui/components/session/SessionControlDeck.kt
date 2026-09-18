package com.luminaflex.ui.components.session

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.luminaflex.domain.model.CompanionFavorite
import com.luminaflex.domain.model.CompanionFavoriteSource
import com.luminaflex.engine.protocol.*
import com.luminaflex.engine.sunshine.SunshineStreamController
import com.luminaflex.engine.sunshine.SunshineStreamState
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlin.math.max
import kotlin.math.pow

/** A touch-sized companion to Omarchy's framed windows and command menu. */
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
    actionStatus: String? = null,
    canUndo: Boolean = false,
    onUndo: () -> Unit = {},
    fullScreen: Boolean = false,
    hostName: String? = null,
    favorites: List<CompanionFavorite> = emptyList(),
    onToggleFavorite: (CompanionFavorite) -> Unit = {},
    modifier: Modifier = Modifier,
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
    var toolPage by rememberSaveable { mutableStateOf<String?>(null) }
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
    val enabled = snapshot?.supported == true && !watchOnly && errorMessage == null && snapshot.operation?.status != "running"
    MaterialTheme(colorScheme = scheme) {
        Surface(modifier.fillMaxWidth().then(if (fullScreen) Modifier.fillMaxHeight() else Modifier.heightIn(min = 420.dp)), color = bg, contentColor = fg) {
            BoxWithConstraints {
                val toolHeight = maxHeight
                Box(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize()) {
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(hostName?.takeIf { it.isNotBlank() } ?: "Omarchy", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val videoStatus = when {
                                !sunshineVideoEnabled -> "Video off"
                                sunshineState.phase == com.luminaflex.engine.sunshine.SunshineStreamPhase.FAILED -> "Video interrupted"
                                sunshineState.phase == com.luminaflex.engine.sunshine.SunshineStreamPhase.STREAMING -> null
                                else -> "Connecting"
                            }
                            videoStatus?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = fg.copy(alpha = .65f)) }
                            val connecting = (loading && snapshot == null) ||
                                (sunshineVideoEnabled && sunshineIdentityAvailable && sunshineError == null &&
                                    sunshineState.phase in listOf(com.luminaflex.engine.sunshine.SunshineStreamPhase.IDLE, com.luminaflex.engine.sunshine.SunshineStreamPhase.WAITING_FOR_SURFACE, com.luminaflex.engine.sunshine.SunshineStreamPhase.CONNECTING))
                            if (connecting) {
                                TextButton(onClick = onDismiss) { Text("Cancel") }
                            } else {
                                var screenshotMenu by remember { mutableStateOf(false) }
                                Box {
                                    IconButton(onClick = { screenshotMenu = true }, enabled = !screenshotBusy && sunshineVideoEnabled && sunshineState.phase == com.luminaflex.engine.sunshine.SunshineStreamPhase.STREAMING) {
                                        Icon(Icons.Rounded.PhotoCamera, "Screenshot")
                                    }
                                    DropdownMenu(screenshotMenu, { screenshotMenu = false }) {
                                        DropdownMenuItem(text = { Text("Save screenshot") }, onClick = { screenshotMenu = false; onScreenshot(false) })
                                        DropdownMenuItem(text = { Text("Copy screenshot") }, onClick = { screenshotMenu = false; onScreenshot(true) })
                                    }
                                }
                                if (canUndo && enabled) TextButton(onClick = onUndo) { Text("Undo") }
                                var connectionMenu by remember { mutableStateOf(false) }
                                Box {
                                    IconButton(onClick = { connectionMenu = true }) { Icon(Icons.Rounded.MoreHoriz, "Session options") }
                                    DropdownMenu(connectionMenu, { connectionMenu = false }) {
                                        DropdownMenuItem(text = { Text("Send image…") }, enabled = enabled,
                                            onClick = { connectionMenu = false; onSendImage() })
                                        DropdownMenuItem(text = { Text(if (sunshineVideoEnabled) "Turn video off" else "Turn video on") },
                                            onClick = { connectionMenu = false; onSunshineVideoEnabledChange(!sunshineVideoEnabled) })
                                        DropdownMenuItem(text = { Text("Reconnect") }, onClick = { connectionMenu = false; onReconnect() })
                                        DropdownMenuItem(text = { Text("Disconnect") }, onClick = { connectionMenu = false; onDismiss() })
                                    }
                                }
                            }
                        }
                        if (watchOnly || errorMessage != null) Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(if (watchOnly) "View only" else "Desktop controls disconnected", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            if (errorMessage != null) TextButton(onClick = onReconnect) { Text("Reconnect") }
                        }
                        if (snapshot?.supported == true) {
                            CompanionLiveRemote(snapshot, enabled, onInvokeAction, sunshineController, sunshineState,
                                sunshineVideoEnabled, sunshineIdentityAvailable, sunshinePairing, sunshinePairingPin, sunshineHost, sunshineError,
                                onRetry = { if (sunshineIdentityAvailable) onStartSunshine() else onProbeSunshine() },
                                onPair = onBeginSunshinePairing, onCancelPair = onCancelSunshinePairing,
                                onDeck = { toolPage = "deck" }, onMenu = { toolPage = "menu" },
                                modifier = Modifier.weight(1f).padding(horizontal = 8.dp, vertical = 4.dp))
                        } else Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                if (loading) CircularProgressIndicator(Modifier.size(24.dp))
                                Text(errorMessage ?: snapshot?.message ?: "Connecting to your computer…", style = MaterialTheme.typography.bodyMedium)
                                if (!loading) TextButton(onClick = onReconnect) { Text("Reconnect") }
                            }
                        }
                    }
                    // Tools cover the remote but keep its native video surface mounted.
                    if (toolPage != null && snapshot != null) Surface(Modifier.fillMaxSize(), color = bg) {
                        if (toolPage == "menu") pages.SaveableStateProvider("menu") {
                            CompanionMenu(snapshot.menu, enabled, fg, accent, onInvokeAction, favorites, onToggleFavorite, onDismiss = { toolPage = null })
                        } else {
                            com.luminaflex.ui.platform.LuminaBackHandler { toolPage = null }
                            Column(Modifier.fillMaxSize()) {
                                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text("Deck", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                                    TextButton(onClick = { toolPage = null }) { Text("Done") }
                                }
                                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp)) {
                                    pages.SaveableStateProvider("deck") {
                                        CompanionActionDeck(snapshot, favorites, enabled, onInvokeAction, onToggleFavorite, compactHeight = toolHeight.takeIf { it < 480.dp })
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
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
    val background = Color(0xFF1A1B26)
    val foreground = Color(0xFFC0CAF5)
    val accent = Color(0xFF7AA2F7)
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
