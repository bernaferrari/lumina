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
    var selectedPage by rememberSaveable { mutableStateOf("remote") }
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
        Surface(
            modifier.fillMaxWidth().then(if (fullScreen) Modifier.fillMaxHeight() else Modifier),
            color = bg,
            contentColor = fg,
            shape = RectangleShape,
        ) {
            BoxWithConstraints {
                val compactRemote = maxHeight < 720.dp
                val compactLandscape = maxWidth > maxHeight && maxHeight < 480.dp
                val compactDeckHeight = maxHeight.takeIf { compactLandscape }
                val boundedRemote = fullScreen && maxHeight >= 580.dp && LocalDensity.current.fontScale <= 1.3f
            Column {
                // The shell bar stays put while the selected page scrolls.
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f).padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(hostName?.takeIf { it.isNotBlank() } ?: "Omarchy", style = MaterialTheme.typography.titleMedium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (errorMessage == null && !watchOnly && snapshot?.supported == true && actionStatus == null) {
                            Box(Modifier.size(6.dp).clip(RoundedCornerShape(3.dp)).background(accent).semantics { contentDescription = "Connected" })
                        } else Text(when {
                            errorMessage != null -> "Connection needs attention"
                            watchOnly -> "View only"
                            snapshot?.supported == true -> actionStatus ?: "Connected"
                            loading -> "Connecting…"
                            else -> "Offline"
                        }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = fg.copy(alpha = 0.7f))
                    }
                    if (canUndo && enabled) {
                        TextButton(onClick = onUndo, modifier = Modifier.heightIn(min = 48.dp)) { Text("Undo") }
                    }
                    var connectionMenu by remember { mutableStateOf(false) }
                    Box {
                        IconButton(onClick = { connectionMenu = true }) { Icon(Icons.Rounded.MoreHoriz, "Connection options") }
                        DropdownMenu(expanded = connectionMenu, onDismissRequest = { connectionMenu = false }) {
                            DropdownMenuItem(
                                text = { Text(if (errorMessage != null) "Reconnect" else "Refresh desktop") },
                                enabled = !loading || errorMessage != null,
                                onClick = { connectionMenu = false; if (errorMessage != null) onReconnect() else onRefresh() },
                            )
                            DropdownMenuItem(text = { Text(if (fullScreen) "Disconnect" else "Close controls") }, onClick = { connectionMenu = false; onDismiss() })
                        }
                    }
                }

                Column(
                    Modifier.weight(1f, fill = fullScreen)
                        .then(if (selectedPage != "desktop" && (selectedPage != "remote" || !boundedRemote)) Modifier.verticalScroll(contentScrollState) else Modifier)
                        .padding(horizontal = if (selectedPage == "remote") 8.dp else 16.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    when {
                        loading && snapshot == null -> {
                            LinearProgressIndicator(Modifier.fillMaxWidth(), color = accent)
                            Text("Connecting to your desktop…", style = MaterialTheme.typography.bodyMedium)
                        }
                        snapshot == null || !snapshot.supported -> {
                            Text(errorMessage ?: snapshot?.message ?: "Desktop controls are unavailable.")
                            OutlinedButton(onClick = onReconnect, shape = RectangleShape) { Text("RECONNECT") }
                        }
                        else -> {
                            if (watchOnly ||
                                errorMessage != null
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        if (watchOnly) "View only — controls paused" else "Connection interrupted. Your desktop controls are paused.",
                                        style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (errorMessage != null) TextButton(onClick = onReconnect) { Text("Reconnect") }
                                }
                            }
                            snapshot.operation?.let { op ->
                                Text("${op.label} · ${op.status}", style = MaterialTheme.typography.bodySmall, color = accent)
                            }
                            if (selectedPage == "menu") {
                                pages.SaveableStateProvider("menu") {
                                    CompanionMenu(snapshot.menu, enabled, fg, accent, onInvokeAction, favorites, onToggleFavorite)
                                }
                            } else if (selectedPage == "deck") {
                                pages.SaveableStateProvider("deck") {
                                    CompanionActionDeck(snapshot, favorites, enabled, onInvokeAction, onToggleFavorite, compactHeight = compactDeckHeight)
                                }
                            } else if (selectedPage == "remote") {
                                pages.SaveableStateProvider("remote") {
                                    CompanionRemotePad(snapshot, enabled, onInvokeAction, compact = compactRemote, onPreview = onPreview,
                                        preview = preview, previewLoading = previewLoading, previewError = previewError,
                                        sunshineController = sunshineController, sunshineState = sunshineState,
                                        sunshineIdentityAvailable = sunshineIdentityAvailable, sunshinePairing = sunshinePairing, sunshinePairingPin = sunshinePairingPin, sunshineHost = sunshineHost,
                                        sunshineError = sunshineError, onProbeSunshine = onProbeSunshine,
                                        onBeginSunshinePairing = onBeginSunshinePairing, onCancelSunshinePairing = onCancelSunshinePairing,
                                        onStartSunshine = onStartSunshine, onStopSunshine = onStopSunshine,
                                        bounded = boundedRemote, landscapeHeight = compactDeckHeight?.minus(130.dp)) {
                                        selectedPage = "desktop"
                                        scope.launch { contentScrollState.scrollTo(0) }
                                    }
                                }
                            } else {
                                pages.SaveableStateProvider("desktop") {
                                    CompanionDesktopPage(snapshot, enabled, onInvokeAction, preview, previewLoading, onPreview)
                                }
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf("remote" to "Remote", "desktop" to "Desktop", "deck" to "Deck", "menu" to "Menu").forEach { (page, label) ->
                        val selected = selectedPage == page
                        Column(
                            Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).selectable(selected, role = Role.Tab, onClick = {
                                selectedPage = page
                                scope.launch { contentScrollState.scrollTo(0) }
                            }).background(if (selected) accent.copy(alpha = 0.08f) else Color.Transparent),
                        ) {
                            val icon = when (page) {
                                "remote" -> Icons.Rounded.TouchApp
                                "menu" -> Icons.Rounded.Search
                                "deck" -> Icons.Rounded.GridView
                                else -> Icons.Rounded.DesktopWindows
                            }
                            val tint = if (selected) accent else fg.copy(alpha = 0.7f)
                            Column(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(vertical = 6.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically)) {
                                Icon(icon, null, Modifier.size(18.dp), tint = tint)
                                Text(label, style = MaterialTheme.typography.labelSmall, color = tint)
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
