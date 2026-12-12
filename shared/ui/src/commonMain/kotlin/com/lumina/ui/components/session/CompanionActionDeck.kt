package com.lumina.ui.components.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.material3.ButtonDefaults
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.CompanionDeckLayout
import com.lumina.domain.model.CompanionFavorite
import com.lumina.domain.model.CompanionFavoriteSource
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionActionKind
import com.lumina.engine.protocol.DesktopCompanionMenuItem
import com.lumina.engine.protocol.DesktopCompanionOperation
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.ui.components.LuminaChip
import com.lumina.ui.components.LuminaSearchField
import com.lumina.ui.components.OmarchyOutlinedButton
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.components.modalAction
import com.lumina.ui.platform.LuminaHapticType
import com.lumina.ui.platform.rememberLuminaHaptics
import com.lumina.ui.res.*
import com.lumina.ui.theme.LuminaCorners
import com.lumina.ui.theme.LuminaIconSize
import org.jetbrains.compose.resources.stringResource

/** Catalog contains references to advertised actions, never client-provided commands. */
internal fun deckCatalog(snapshot: DesktopCompanionSnapshot): List<CompanionFavorite> {
    if (!snapshot.supported) return emptyList()
    val menu = CompanionMenuIndex(snapshot.menu)
    return (
        snapshot.shortcuts.filter { it.id.isNotBlank() && it.label.isNotBlank() }.map {
            CompanionFavorite(CompanionFavoriteSource.SHORTCUT, it.id, it.label)
        } + snapshot.menu.filter { menu.action(it.id) != null }.map {
            CompanionFavorite(CompanionFavoriteSource.MENU, it.id, it.label)
        }
        ).distinctBy { it.key }
}

internal fun starterDeck(snapshot: DesktopCompanionSnapshot): List<CompanionFavorite> {
    val order = listOf("workspace_previous", "workspace_next", "fullscreen", "floating", "scratchpad", "menu", "theme_menu")
    val catalog = deckCatalog(snapshot).associateBy { it.key }
    return order.mapNotNull { catalog["SHORTCUT:semantic:$it"] }
}

/**
 * Resolve the saved column preference against the current usable width. A
 * preference never forces overflow: a narrow surface caps the requested
 * number of columns at the responsive automatic count.
 */
internal fun companionDeckColumnCount(layout: CompanionDeckLayout, maxWidth: Float, fontScale: Float): Int {
    val automatic = ((maxWidth + 12f) / (156f * fontScale.coerceAtLeast(1f) + 12f)).toInt().coerceIn(1, 3)
    return (layout.requestedColumns ?: automatic).coerceIn(1, automatic)
}

/** Only actions that start another host operation conflict with a running one. */
internal fun companionOperationBlocksAction(action: DesktopCompanionAction, operation: DesktopCompanionOperation?): Boolean {
    if (operation?.status != "running") return false
    // The host serializes this entire operation family, so mirror that lock
    // for every action that could start another fixed operation.
    return action.kind in setOf(
        DesktopCompanionActionKind.MENU,
        DesktopCompanionActionKind.MENU_ACTION,
        DesktopCompanionActionKind.THEME,
        DesktopCompanionActionKind.THEME_MENU,
        DesktopCompanionActionKind.SYSTEM_MENU,
    )
}

@Composable
internal fun localizedCompanionOperationUnavailableReason(operation: DesktopCompanionOperation?): String = stringResource(
    Res.string.companion_deck_operation_running,
    operation?.label?.takeIf { it.isNotBlank() } ?: stringResource(Res.string.companion_deck_another_host_operation),
)

@Composable
internal fun CompanionActionDeck(
    snapshot: DesktopCompanionSnapshot,
    favorites: List<CompanionFavorite>,
    enabled: Boolean,
    onInvoke: (DesktopCompanionAction) -> Unit,
    onToggle: (CompanionFavorite) -> Unit,
    onMove: (String, Int) -> Unit = { _, _ -> },
    layout: CompanionDeckLayout = CompanionDeckLayout.AUTO,
    onLayoutChange: (CompanionDeckLayout) -> Unit = {},
    compactHeight: Dp? = null,
    onDismiss: (() -> Unit)? = null,
    unavailableReason: String? = null,
    onRetry: (() -> Unit)? = null,
    onLoadIcons: CompanionIconLoader? = null,
) {
    val compact = compactHeight != null
    // Leave room for the host bar, deck toolbar, navigation, and spacing.
    // Larger text can grow a pad beyond this minimum; the page still scrolls.
    val padHeight = compactHeight?.let { ((it - 184.dp) / 2).coerceIn(48.dp, 88.dp) } ?: 144.dp
    var editing by rememberSaveable { mutableStateOf(false) }
    var confirmation by remember { mutableStateOf<DesktopCompanionMenuItem?>(null) }
    val catalog = remember(snapshot) { deckCatalog(snapshot) }
    val current = catalog.associateBy { it.key }
    val pads = if (favorites.isEmpty()) starterDeck(snapshot) else favorites.distinctBy { it.key }.map { current[it.key] ?: it }
    val padIcons = pads.mapNotNull { favorite ->
        snapshot.menu.firstOrNull { it.id == favorite.id && favorite.source == CompanionFavoriteSource.MENU }?.icon
    }
    val loadedIcons = rememberCompanionIconAssets(padIcons, onLoadIcons)
    Column(verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                // The tab already says "Pinned"; the header just explains the pads.
                Text(
                    stringResource(Res.string.ui_run_on_the_computer_in_one_tap_9bb48c),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OmarchyTextButton(onClick = { editing = true }, modifier = Modifier.heightIn(min = 48.dp)) {
                Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Sliders, null, Modifier.size(LuminaIconSize.Small))
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Text(stringResource(Res.string.edit))
            }
            if (onDismiss != null) {
                IconButton(onClick = onDismiss) {
                    Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Close, stringResource(Res.string.companion_deck_close_cd))
                }
            }
        }
        if (pads.isEmpty()) {
            Text(
                stringResource(
                    if (compact) {
                        Res.string.companion_deck_no_actions_pinned
                    } else {
                        Res.string.companion_deck_empty_description
                    },
                ),
                style = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge,
            )
            OmarchyOutlinedButton(onClick = { editing = true }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(Res.string.companion_deck_choose_buttons))
            }
        } else {
            BoxWithConstraints {
                val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
                val columns = companionDeckColumnCount(layout, maxWidth.value, fontScale)
                Column(verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp)) {
                    pads.chunked(columns).forEach { row ->
                        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            row.forEach { favorite ->
                                key(favorite.key) {
                                    val action = resolveFavoriteAction(favorite, snapshot)
                                    val disabledReason = when {
                                        action == null -> stringResource(Res.string.companion_deck_action_not_advertised)
                                        !enabled -> unavailableReason ?: stringResource(Res.string.companion_deck_actions_disabled)
                                        companionOperationBlocksAction(action, snapshot.operation) ->
                                            localizedCompanionOperationUnavailableReason(snapshot.operation)
                                        else -> null
                                    }
                                    DeckPad(
                                        favorite,
                                        action != null && enabled && disabledReason == null,
                                        disabledReason,
                                        resolveCompanionIcon(
                                            snapshot.menu.firstOrNull {
                                                it.id == favorite.id && favorite.source == CompanionFavoriteSource.MENU
                                            }?.icon,
                                            loadedIcons,
                                        ),
                                        Modifier.weight(1f).fillMaxHeight(),
                                        compact,
                                        padHeight,
                                    ) {
                                        val menuItem = snapshot.menu.firstOrNull {
                                            favorite.source == CompanionFavoriteSource.MENU && it.id == favorite.id
                                        }
                                        if (menuItem != null && isDestructiveMenuItem(menuItem)) {
                                            confirmation = menuItem
                                        } else {
                                            action?.let(onInvoke)
                                        }
                                    }
                                }
                            }
                            repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                }
            }
            if (!enabled && unavailableReason != null) {
                Text(unavailableReason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (onRetry != null) {
                    OmarchyTextButton(onClick = onRetry) { Text(stringResource(Res.string.ux_try_again)) }
                }
            }
        }
    }
    confirmation?.let { item ->
        CompanionMenuActionConfirmation(
            item = item,
            snapshot = snapshot,
            enabled = enabled,
            onInvoke = onInvoke,
            onDismiss = { confirmation = null },
        )
    }
    if (editing) {
        DeckEditor(
            catalog = catalog,
            favorites = favorites,
            layout = layout,
            onToggle = onToggle,
            onMove = onMove,
            onLayoutChange = onLayoutChange,
        ) { editing = false }
    }
}

@Composable
private fun DeckPad(
    favorite: CompanionFavorite,
    enabled: Boolean,
    status: String?,
    hostIcon: com.lumina.engine.protocol.DesktopCompanionAsset?,
    modifier: Modifier,
    compact: Boolean,
    padHeight: Dp,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val haptics = rememberLuminaHaptics()
    val colors = MaterialTheme.colorScheme
    val unavailableState = status?.let { stringResource(Res.string.common_unavailable, it) }
    // Direct press feedback stays instantaneous for frequently repeated controls.
    Surface(
        onClick = {
            haptics.perform(LuminaHapticType.Tap)
            onClick()
        },
        enabled = enabled,
        interactionSource = interaction,
        modifier = modifier.heightIn(min = padHeight).graphicsLayer {
            scaleX = if (pressed) 0.97f else 1f
            scaleY = if (pressed) 0.97f else 1f
        }.semantics {
            role = Role.Button
            unavailableState?.let { stateDescription = it }
        },
        shape = LuminaCorners.Pane,
        color = colors.primary.copy(
            alpha = if (pressed) {
                0.22f
            } else if (compact) {
                0.045f
            } else {
                0.07f
            },
        ),
        contentColor = if (enabled) colors.onSurface else colors.onSurfaceVariant,
        border = BorderStroke(
            if (pressed) 2.dp else 1.dp,
            colors.primary.copy(
                alpha = if (pressed) {
                    0.9f
                } else if (compact) {
                    0.22f
                } else {
                    0.3f
                },
            ),
        ),
    ) {
        val bitmap = remember(hostIcon) { hostIcon?.let { decodeCompanionIcon(it.dataBase64, it.mimeType, it.width, it.height) } }
        val iconTint = if (hostIcon?.kind == "menu_glyph") {
            if (enabled) colors.onSurface else colors.onSurfaceVariant
        } else if (enabled) {
            colors.primary
        } else {
            colors.onSurfaceVariant
        }
        if (compact) {
            Row(
                Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (bitmap !=
                    null
                ) {
                    Image(
                        bitmap,
                        null,
                        Modifier.size(22.dp),
                        contentScale = ContentScale.Fit,
                        colorFilter = if (hostIcon?.kind ==
                            "menu_glyph"
                        ) {
                            androidx.compose.ui.graphics.ColorFilter.tint(iconTint)
                        } else {
                            null
                        },
                    )
                } else {
                    Icon(deckIcon(favorite), null, Modifier.size(LuminaIconSize.Large), tint = iconTint)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(favorite.label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
                    if (status != null) Text(status, style = MaterialTheme.typography.labelSmall)
                }
            }
        } else {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (bitmap !=
                    null
                ) {
                    Image(
                        bitmap,
                        null,
                        Modifier.size(32.dp),
                        contentScale = ContentScale.Fit,
                        colorFilter = if (hostIcon?.kind ==
                            "menu_glyph"
                        ) {
                            androidx.compose.ui.graphics.ColorFilter.tint(iconTint)
                        } else {
                            null
                        },
                    )
                } else {
                    Icon(deckIcon(favorite), null, Modifier.size(LuminaIconSize.Hero), tint = iconTint)
                }
                Spacer(Modifier.weight(1f))
                Text(favorite.label, style = MaterialTheme.typography.titleMedium)
                if (status != null) Text(status, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

private fun deckIcon(favorite: CompanionFavorite): ImageVector = when (favorite.id.removePrefix("semantic:")) {
    "workspace_previous" -> com.lumina.ui.components.home.OmarchyHomeIcons.ChevronLeft
    "workspace_next" -> com.lumina.ui.components.home.OmarchyHomeIcons.Forward
    "fullscreen" -> com.lumina.ui.components.home.OmarchyHomeIcons.Fullscreen
    "floating" -> com.lumina.ui.components.home.OmarchyHomeIcons.PictureInPicture
    "scratchpad" -> com.lumina.ui.components.home.OmarchyHomeIcons.Box
    "menu" -> com.lumina.ui.components.home.OmarchyHomeIcons.Apps
    "theme_menu" -> com.lumina.ui.components.home.OmarchyHomeIcons.Theme
    "focus_left" -> com.lumina.ui.components.home.OmarchyHomeIcons.Back
    "focus_right" -> com.lumina.ui.components.home.OmarchyHomeIcons.ArrowRight
    "focus_up" -> com.lumina.ui.components.home.OmarchyHomeIcons.ArrowUp
    "focus_down" -> com.lumina.ui.components.home.OmarchyHomeIcons.ArrowDown
    else -> if (favorite.source ==
        CompanionFavoriteSource.MENU
    ) {
        com.lumina.ui.components.home.OmarchyHomeIcons.Apps
    } else {
        com.lumina.ui.components.home.OmarchyHomeIcons.Keyboard
    }
}

@Composable
private fun DeckEditor(
    catalog: List<CompanionFavorite>,
    favorites: List<CompanionFavorite>,
    layout: CompanionDeckLayout,
    onToggle: (CompanionFavorite) -> Unit,
    onMove: (String, Int) -> Unit,
    onLayoutChange: (CompanionDeckLayout) -> Unit,
    onDismiss: () -> Unit,
) {
    // The same frame as every other modal: platform sheet on phones, pinned dialog elsewhere.
    com.lumina.ui.components.LuminaDialogFrame(
        title = { Text(stringResource(Res.string.companion_deck_editor_title), style = com.lumina.ui.components.modalTitleStyle()) },
        onDismiss = onDismiss,
        scrollContent = false,
        footer = {
            com.lumina.ui.components.OmarchyButton(onClick = onDismiss, modifier = Modifier.modalAction()) {
                Text(stringResource(Res.string.done))
            }
        },
    ) {
        DeckEditorContent(
            catalog = catalog,
            favorites = favorites,
            layout = layout,
            onToggle = onToggle,
            onDismiss = onDismiss,
            modifier = Modifier.imePadding(),
            onMove = onMove,
            onLayoutChange = onLayoutChange,
            framed = true,
        )
    }
}

/** One scrolling surface keeps actions reachable even with a landscape keyboard. */
@Composable
internal fun DeckEditorContent(
    catalog: List<CompanionFavorite>,
    favorites: List<CompanionFavorite>,
    onToggle: (CompanionFavorite) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    onMove: (String, Int) -> Unit = { _, _ -> },
    layout: CompanionDeckLayout = CompanionDeckLayout.AUTO,
    onLayoutChange: (CompanionDeckLayout) -> Unit = {},
    framed: Boolean = false,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val selected = favorites.map { it.key }.toSet()
    val available = catalog.map { it.key }.toSet()
    val choices = (favorites.filter { it.key !in available } + catalog).filter { it.label.contains(query.trim(), ignoreCase = true) }
    LazyColumn(
        modifier.fillMaxWidth(),
        contentPadding = PaddingValues(if (framed) 0.dp else 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Inside a modal frame the frame draws the title and close button.
        if (!framed) {
            item(key = "heading") {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(Res.string.companion_deck_editor_title),
                        style = MaterialTheme.typography.headlineSmall,
                        modifier = Modifier.weight(1f),
                    )
                    OmarchyTextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(Res.string.done))
                    }
                }
            }
        }
        item(key = "intro") {
            Text(stringResource(Res.string.companion_deck_editor_intro), style = MaterialTheme.typography.bodyMedium)
        }
        item(key = "layout") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(Res.string.companion_deck_layout_title), style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(Res.string.companion_deck_layout_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CompanionDeckLayout.choices.forEach { option ->
                        val optionLabel = companionDeckLayoutLabel(option)
                        val layoutContentDescription = stringResource(Res.string.companion_deck_layout_content_description, optionLabel)
                        val layoutStateDescription = stringResource(
                            if (layout == option) {
                                Res.string.settings_selected
                            } else {
                                Res.string.settings_not_selected
                            },
                        )
                        LuminaChip(
                            selected = layout == option,
                            onClick = { onLayoutChange(option) },
                            label = optionLabel,
                            modifier = Modifier.heightIn(min = 48.dp).semantics {
                                contentDescription = layoutContentDescription
                                stateDescription = layoutStateDescription
                            },
                        )
                    }
                }
            }
        }
        item(key = "search") {
            LuminaSearchField(query, { query = it }, stringResource(Res.string.companion_deck_find_action))
        }
        if (choices.isEmpty()) {
            item(key = "empty") {
                Text(stringResource(Res.string.companion_deck_no_actions_found), modifier = Modifier.padding(vertical = 20.dp))
            }
        }
        items(choices, key = { it.key }) { favorite ->
            val savedIndex = favorites.indexOfFirst { it.key == favorite.key }
            val moveEarlierDescription = stringResource(Res.string.companion_deck_move_earlier, favorite.label)
            val moveLaterDescription = stringResource(Res.string.companion_deck_move_later, favorite.label)
            Surface(
                checked = favorite.key in selected,
                onCheckedChange = { onToggle(favorite) },
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth(),
                shape = LuminaCorners.Pane,
            ) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        deckIcon(favorite),
                        null,
                        Modifier.padding(end = 14.dp).size(LuminaIconSize.Large),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Column(Modifier.weight(1f)) {
                        Text(favorite.label, style = MaterialTheme.typography.bodyLarge)
                        Text(
                            if (favorite.key !in
                                available
                            ) {
                                stringResource(Res.string.companion_deck_unavailable_remove)
                            } else if (favorite.source ==
                                CompanionFavoriteSource.MENU
                            ) {
                                stringResource(Res.string.companion_deck_menu_action)
                            } else {
                                stringResource(Res.string.companion_deck_shortcut)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (savedIndex >= 0) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            IconButton(
                                onClick = { onMove(favorite.key, -1) },
                                enabled = savedIndex > 0,
                                modifier = Modifier.size(48.dp).semantics {
                                    contentDescription = moveEarlierDescription
                                },
                            ) { Icon(com.lumina.ui.components.home.OmarchyHomeIcons.ArrowUp, null) }
                            IconButton(
                                onClick = { onMove(favorite.key, 1) },
                                enabled = savedIndex < favorites.lastIndex,
                                modifier = Modifier.size(48.dp).semantics {
                                    contentDescription = moveLaterDescription
                                },
                            ) { Icon(com.lumina.ui.components.home.OmarchyHomeIcons.ArrowDown, null) }
                        }
                    }
                    Checkbox(checked = favorite.key in selected, onCheckedChange = null, modifier = Modifier.clearAndSetSemantics {})
                }
            }
        }
    }
}

@Composable
private fun companionDeckLayoutLabel(layout: CompanionDeckLayout): String = stringResource(
    when (layout) {
        CompanionDeckLayout.AUTO -> Res.string.aui_transport_label_auto
        CompanionDeckLayout.ONE_COLUMN -> Res.string.companion_deck_layout_one_column
        CompanionDeckLayout.TWO_COLUMNS -> Res.string.companion_deck_layout_two_columns
        CompanionDeckLayout.THREE_COLUMNS -> Res.string.companion_deck_layout_three_columns
    },
)
