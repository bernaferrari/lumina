package com.lumina.ui.components.session
import com.lumina.ui.theme.LuminaIconSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.*
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.CompanionDeckLayout
import com.lumina.domain.model.CompanionFavorite
import com.lumina.engine.protocol.*
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionAsset
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.stringResource

/** The modal tool pages over the remote: Menu/Pinned tabs, the Windows overview and Arrange. */
@Composable
internal fun SessionDeckToolPanels(
    toolPageState: MutableState<String?>,
    snapshot: DesktopCompanionSnapshot?,
    enabled: Boolean,
    toolWidth: Dp,
    toolHeight: Dp,
    compactHeader: Boolean,
    errorMessage: String?,
    loading: Boolean,
    watchOnly: Boolean,
    actionStatus: String?,
    actionFailed: Boolean,
    onDismissActionStatus: (() -> Unit)?,
    favorites: List<CompanionFavorite>,
    deckLayout: CompanionDeckLayout,
    pages: SaveableStateHolder,
    windowPickerState: WindowPickerState,
    selection: SessionSelectionCoordinator,
    openToolSection: (String) -> Unit,
    pinWindows: () -> Unit,
    onInvokeAction: (DesktopCompanionAction) -> Unit,
    onRefresh: () -> Unit,
    onToggleFavorite: (CompanionFavorite) -> Unit,
    onMoveFavorite: (String, Int) -> Unit,
    onDeckLayoutChange: (CompanionDeckLayout) -> Unit,
    onLoadIcons: (suspend (List<String>) -> Result<List<DesktopCompanionAsset>>)?,
) {
    val l10nCloseMenu = stringResource(Res.string.session_close_menu)
    val l10nBackToWindows = stringResource(Res.string.session_back_to_windows)
    val l10nClose = stringResource(Res.string.session_close)
    var toolPage by toolPageState
    val scheme = MaterialTheme.colorScheme
    val fg = scheme.onSurface
    val accent = scheme.primary
    // Tools cover the remote while its video surface stays mounted.
    if (toolPage in setOf("menu", "deck") && snapshot != null) {
        // Match the notice's two text lines, 20dp text padding, 48dp dismiss
        // target and this slot's 8dp padding even before any feedback arrives.
        val feedbackHeight = with(LocalDensity.current) {
            (MaterialTheme.typography.bodySmall.lineHeight.toDp() * 2 + 20.dp).coerceAtLeast(48.dp) + 8.dp
        }
        val feedbackMessage = actionStatus?.takeIf { errorMessage == null && it.isNotBlank() }
        val feedbackScroll = rememberScrollState()
        FineControlToolPanel(toolWidth, toolHeight, onDismiss = { toolPage = null }) {
            Column(
                Modifier.fillMaxWidth().heightIn(
                    max = (toolHeight - 24.dp).coerceAtLeast(0.dp).coerceAtMost(600.dp),
                ),
            ) {
                // One header for the whole panel: two tabs and the only close.
                Row(
                    Modifier.fillMaxWidth().padding(start = 8.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ToolTab(
                        stringResource(Res.string.ui_menu_57f5f5),
                        toolPage == "menu",
                        accent,
                        fg,
                        Modifier.weight(1f),
                    ) {
                        openToolSection("menu")
                    }
                    ToolTab(
                        stringResource(Res.string.ui_pinned_f93121),
                        toolPage == "deck",
                        accent,
                        fg,
                        Modifier.weight(1f),
                    ) {
                        openToolSection("deck")
                    }
                    IconButton(onClick = { toolPage = null }) {
                        Icon(
                            com.lumina.ui.components.home.OmarchyHomeIcons.Close,
                            l10nCloseMenu,
                            Modifier.size(LuminaIconSize.Medium),
                            tint = fg,
                        )
                    }
                }
                if (errorMessage != null) {
                    Column(
                        Modifier.fillMaxWidth().background(scheme.errorContainer)
                            .padding(horizontal = 16.dp, vertical = 8.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    ) {
                        Text(
                            errorMessage,
                            color = scheme.onErrorContainer,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        OmarchyTextButton(onClick = onRefresh, enabled = !loading) {
                            Text(
                                stringResource(Res.string.ui_refresh_controls_24873c),
                                color = scheme.onErrorContainer,
                            )
                        }
                    }
                }
                HorizontalDivider(color = scheme.outlineVariant)
                Box(Modifier.weight(1f, fill = false).fillMaxWidth()) {
                    if (toolPage == "menu") {
                        pages.SaveableStateProvider("menu") {
                            CompanionMenu(
                                snapshot.menu, enabled, fg, accent, onInvokeAction,
                                favorites, onToggleFavorite, operation = snapshot.operation,
                                loading = snapshot.menuLoading,
                                onLoadIcons = onLoadIcons,
                                onDismiss = { toolPage = null },
                            )
                        }
                    } else {
                        Column(
                            Modifier.fillMaxWidth().verticalScroll(
                                rememberScrollState(),
                            ).padding(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 12.dp),
                        ) {
                            pages.SaveableStateProvider("deck") {
                                CompanionActionDeck(
                                    snapshot, favorites, enabled, onInvokeAction, onToggleFavorite, onMoveFavorite,
                                    layout = deckLayout, onLayoutChange = onDeckLayoutChange,
                                    compactHeight = toolHeight * .8f - 64.dp, onDismiss = null,
                                    unavailableReason = companionControlsUnavailableReason(
                                        snapshot,
                                        watchOnly,
                                        errorMessage,
                                    )?.let { stringResource(it) },
                                    onRetry = if (errorMessage != null && !watchOnly) onRefresh else null,
                                    onLoadIcons = onLoadIcons,
                                )
                            }
                        }
                    }
                }
                Box(
                    Modifier.fillMaxWidth().height(feedbackHeight)
                        // Empty reserved space must not become an accessibility scroll region.
                        .then(if (feedbackMessage == null) Modifier else Modifier.verticalScroll(feedbackScroll))
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    feedbackMessage?.let { status ->
                        CompanionActionNotice(status, failed = actionFailed, onDismiss = onDismissActionStatus)
                    }
                }
            }
        }
    }
    if (toolPage == "overview" && snapshot != null) {
        FineControlToolPanel(toolWidth, toolHeight, onDismiss = { toolPage = null }) {
            pages.SaveableStateProvider("windows") {
                CompanionWindowPicker(
                    snapshot,
                    enabled,
                    onInvokeAction,
                    state = windowPickerState,
                    selection = selection,
                    onClose = { toolPage = null },
                    onFocused = { toolPage = null },
                    onArrange = { toolPage = "arrange" },
                    // Pinning to the side needs a side: not on a phone.
                    onPinToggle = if (compactHeader) null else pinWindows,
                )
            }
        }
    }
    if (toolPage == "arrange" && snapshot != null) {
        FineControlToolPanel(toolWidth, toolHeight, onDismiss = { toolPage = null }) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                // Same header as every tool panel: back, title, close.
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { toolPage = "overview" }) {
                        Icon(
                            com.lumina.ui.components.home.OmarchyHomeIcons.Back,
                            l10nBackToWindows,
                            Modifier.size(LuminaIconSize.Medium),
                            tint = fg,
                        )
                    }
                    Text(
                        stringResource(Res.string.ui_arrange_windows_6f0c20),
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    IconButton(onClick = { toolPage = null }) {
                        Icon(
                            com.lumina.ui.components.home.OmarchyHomeIcons.Close,
                            l10nClose,
                            Modifier.size(LuminaIconSize.Medium),
                            tint = fg,
                        )
                    }
                }
                CompanionWindowOverview(snapshot, enabled, onInvokeAction)
            }
        }
    }
}

/** A Tools tab: the selected one carries the accent and a rule under its label. */
@Composable
private fun ToolTab(label: String, selected: Boolean, accent: Color, fg: Color, modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier.heightIn(min = 48.dp)
            .selectable(selected, role = Role.Tab, onClick = onClick)
            .drawBehind {
                if (selected) {
                    val rule = 2.dp.toPx()
                    drawRect(accent, Offset(size.width * 0.2f, size.height - rule), Size(size.width * 0.6f, rule))
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        // Weight and full ink carry the selection, so pale accents (White, Lumon) still read.
        Text(
            label,
            color = if (selected) fg else fg.copy(alpha = 0.6f),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) androidx.compose.ui.text.font.FontWeight.Bold else androidx.compose.ui.text.font.FontWeight.Normal,
        )
    }
}
