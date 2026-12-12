package com.lumina.ui.components.session

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lumina.engine.protocol.*
import com.lumina.engine.sunshine.*
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.platform.prefersOnScreenKeyboard
import com.lumina.ui.res.*
import com.lumina.ui.text.asString
import com.lumina.ui.theme.LuminaCorners
import com.lumina.ui.theme.LuminaIconSize
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/**
 * ONE updatable state line for interrupted raw input (4c): repeated failed or
 * uncertain batches update this line instead of stacking a snackbar per
 * batch. "Details" expands the bounded per-batch diagnostics; dismissing is
 * always the user's call.
 */
@Composable
internal fun LiteralInputInterruptionLine(
    interruption: com.lumina.ui.viewmodel.session.LiteralInputInterruption,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val l10nHideDetails = stringResource(Res.string.session_hide_details)
    val l10nDetails = stringResource(Res.string.session_details)
    val localizedDismissInputInterruptionNotice = stringResource(Res.string.ui_dismiss_input_interruption_notice_928648)

    val colors = MaterialTheme.colorScheme
    // Not keyed on the notice: each new failed batch UPDATES the line, and a
    // reader must not have Details snapped shut by the update. Dismiss removes
    // the line from composition, so the next notice starts closed.
    var detailsOpen by rememberSaveable { mutableStateOf(false) }
    Surface(
        shape = LuminaCorners.Pane,
        color = colors.surface.copy(alpha = 0.96f),
        border = BorderStroke(1.dp, colors.outlineVariant),
        modifier = modifier.padding(8.dp).widthIn(max = 440.dp),
    ) {
        Column(Modifier.padding(start = 12.dp, top = 2.dp, end = 2.dp, bottom = 2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(Res.string.ui_remote_input_was_interrupted_c105bc),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.error,
                )
                OmarchyTextButton(onClick = { detailsOpen = !detailsOpen }) {
                    Text(if (detailsOpen) l10nHideDetails else l10nDetails)
                }
                IconButton(onClick = onDismiss) {
                    Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Close, localizedDismissInputInterruptionNotice)
                }
            }
            AnimatedVisibility(detailsOpen) {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 120.dp).verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        pluralStringResource(Res.plurals.sui_interrupted_input_batches, interruption.failures, interruption.failures),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                    )
                    // Newest first: the latest failure is the one to read first.
                    interruption.details.asReversed().forEach { detail ->
                        Text(
                            detail.asString(),
                            Modifier.fillMaxWidth().padding(vertical = 2.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Video-off copy that never promises controls the session lacks (RVW-BB): a
 * companion-capable host keeps window/desktop actions AND literal input (they
 * travel the session connection with the video stopped); a Sunshine-only host
 * has no controls without its stream.
 */
internal fun videoOffEmptyStateBody(companionSupported: Boolean): StringResource = if (companionSupported) {
    Res.string.sui_video_off_body_companion
} else {
    Res.string.sui_video_off_body_sunshine
}

/** Stack labels only where horizontal controls would crowd the available width. */
@Composable
internal fun FineControlDockButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    enabled: Boolean = true,
) {
    OmarchyTextButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = if (compact) 56.dp else 48.dp),
        shape = LuminaCorners.Control,
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
    ) {
        if (compact) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Icon(icon, null, Modifier.size(LuminaIconSize.Medium))
                Text(
                    label,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            }
        } else {
            Icon(icon, null, Modifier.size(LuminaIconSize.Medium))
            Spacer(Modifier.width(8.dp))
            Text(
                label,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
        }
    }
}

/** A floating control in the thumb's corner: big enough to hit without looking. */
/**
 * Picking windows up is the best thing a touch screen does here, and nothing else would
 * tell you it exists. Said once, at the top where it doesn't cover the thumb's corner;
 * gone after the first lift, a tap, or a few seconds.
 */
@Composable
internal fun BoxScope.LiftHint(visible: Boolean, lifting: Boolean) {
    // Desktop and controller-only surfaces never offer this phone gesture.
    // Keep its persisted preference outside those compositions altogether.
    if (!visible) return
    val config: com.lumina.domain.repository.ConfigRepository = org.koin.compose.koinInject()
    var seen by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(Unit) { seen = config.getConfig().viewer.liftHintSeen }
    val scope = rememberCoroutineScope()
    fun dismiss() {
        if (seen == false) {
            seen = true
            scope.launch { config.updateConfig { c -> c.copy(viewer = c.viewer.copy(liftHintSeen = true)) } }
        }
    }
    LaunchedEffect(lifting) { if (lifting) dismiss() }
    LaunchedEffect(visible, seen) {
        if (visible && seen == false) {
            kotlinx.coroutines.delay(9_000)
            dismiss()
        }
    }
    androidx.compose.animation.AnimatedVisibility(
        visible = visible && seen == false,
        enter = androidx.compose.animation.fadeIn(),
        exit = androidx.compose.animation.fadeOut(),
        modifier = Modifier.align(Alignment.TopCenter).padding(top = 12.dp, start = 16.dp, end = 16.dp),
    ) {
        Surface(
            onClick = ::dismiss,
            shape = LuminaCorners.Pane,
            color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.92f),
            contentColor = MaterialTheme.colorScheme.inverseOnSurface,
        ) {
            Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Drag, null, Modifier.size(LuminaIconSize.Medium))
                Text(
                    stringResource(Res.string.ui_touch_and_hold_a_window_to_pick_it_up_drop_it_2e89d4),
                    Modifier.padding(start = 10.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
internal fun ThumbButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = LuminaCorners.Pane,
        color = colors.surfaceContainerHigh.copy(alpha = 0.94f),
        // Unavailable (view only, no input) reads as such, not as a key that silently does nothing.
        contentColor = if (enabled) colors.onSurface else colors.onSurface.copy(alpha = 0.38f),
        border = BorderStroke(1.dp, colors.outlineVariant),
        shadowElevation = 6.dp,
        modifier = Modifier.size(56.dp).semantics { contentDescription = label },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(LuminaIconSize.Large))
        }
    }
}

/** The thumb dock over or under the picture: workspaces and the window carousel, then Windows/Keyboard/Hide. */
@Composable
internal fun CompanionRemoteDock(
    dockModifier: Modifier,
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    invoke: (DesktopCompanionAction) -> Unit,
    unavailableReason: String?,
    onOverview: () -> Unit,
    onMenu: (() -> Unit)?,
    floatingControls: Boolean,
    compactDock: Boolean,
    motionDuration: Int,
    phoneBar: Boolean,
    controlsExpanded: Boolean,
    keyboard: Boolean,
    hideWindowStrip: Boolean,
    videoOnly: Boolean,
    live: Boolean,
    immersive: Boolean,
    keyboardGate: StreamKeyboardGate,
    keyboardStateDescription: String,
    openKeyboard: () -> Unit,
    onHideControls: () -> Unit,
) {
    val l10nWindows = stringResource(Res.string.session_windows)
    val l10nKeyboard = stringResource(Res.string.common_keyboard)
    val l10nHide = stringResource(Res.string.session_hide)
    val colors = MaterialTheme.colorScheme
    val localizedWindows = stringResource(Res.string.ux_windows)
    val localizedHideWindowControls = stringResource(Res.string.ui_hide_window_controls_4a7782)
    Column(
        // Floating over the picture, the dock is one framed strip; a backing
        // panel around it would read as a second frame.
        dockModifier.widthIn(max = 550.dp)
            .then(if (floatingControls) Modifier else Modifier.background(colors.surface.copy(alpha = .96f))),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        AnimatedVisibility(
            visible = !phoneBar && prefersOnScreenKeyboard && controlsExpanded && !keyboard && !hideWindowStrip,
            enter = slideInVertically(tween(motionDuration)) { it / 4 } + fadeIn(tween(motionDuration)),
            exit =
            slideOutVertically(tween(if (motionDuration == 0) 0 else 120)) { it / 4 } +
                fadeOut(tween(if (motionDuration == 0) 0 else 120)),
        ) {
            Column(Modifier.widthIn(max = 550.dp).fillMaxWidth()) {
                // Workspaces within thumb reach: one tap, like Super + number.
                CompanionWorkspaceStrip(
                    snapshot,
                    enabled,
                    onSelect = { id ->
                        companionWorkspaceTargetAction(snapshot, enabled, id)?.let { invoke(it.scopedTo(snapshot)) }
                    },
                    modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 8.dp, bottom = 4.dp),
                    touch = true,
                    onMenu = onMenu,
                )
                CompanionWindowCarousel(snapshot, enabled, invoke, unavailableReason, onOverview)
            }
        }
        if ((!videoOnly || live) && !phoneBar) {
            Row(
                Modifier.widthIn(max = 550.dp).fillMaxWidth()
                    .padding(
                        horizontal = if (floatingControls) 0.dp else 12.dp,
                        vertical = if (videoOnly || floatingControls) 0.dp else 8.dp,
                    )
                    .border(Dp.Hairline, colors.outlineVariant, RectangleShape).background(colors.surface).heightIn(min = 48.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!videoOnly) {
                    FineControlDockButton(
                        l10nWindows,
                        com.lumina.ui.components.home.OmarchyHomeIcons.Grid,
                        onOverview,
                        Modifier.weight(1f).semantics { contentDescription = localizedWindows },
                        compact = compactDock,
                    )
                }
                FineControlDockButton(
                    l10nKeyboard,
                    com.lumina.ui.components.home.OmarchyHomeIcons.Keyboard,
                    openKeyboard,
                    Modifier.weight(1f).semantics {
                        if (!keyboardGate.enabled) stateDescription = keyboardStateDescription
                    },
                    compact = compactDock,
                    enabled = keyboardGate.enabled,
                )
                // The Omarchy menu and pinned buttons open from the ⣿ button beside the
                // workspaces, exactly where Omarchy keeps its menu, so the dock doesn't repeat it.
                // Closing the overlaid controls returns to the same full-screen view (RVW-T).
                if (immersive) {
                    FineControlDockButton(
                        l10nHide,
                        com.lumina.ui.components.home.OmarchyHomeIcons.ChevronDown,
                        onHideControls,
                        Modifier.weight(1f).semantics { contentDescription = localizedHideWindowControls },
                        compact = compactDock,
                    )
                }
            }
        }
    }
}
