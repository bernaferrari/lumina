package com.lumina.ui.components

import com.lumina.ui.theme.LuminaIconSize
import com.lumina.ui.theme.LuminaCorners
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.platform.ModalSheetStyle
import com.lumina.ui.platform.modalSheetStyle
import com.lumina.ui.platform.prefersOnScreenKeyboard
import com.lumina.ui.platform.reducedMotionRequested
import com.lumina.ui.res.*
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/** Below this window width a touch device is a phone: modals rise from the bottom edge. */
internal val PhoneSheetMaxWidth = 600.dp

/** True when a modal on this window should be a bottom sheet rather than a centered dialog. */
internal fun presentsAsSheet(windowWidth: Dp): Boolean = prefersOnScreenKeyboard && windowWidth < PhoneSheetMaxWidth

/** The space every modal leaves above it, so a dialog that grows between steps only grows downward. */
internal fun dialogTopOffset(windowHeight: Dp): Dp = (windowHeight * 0.12f).coerceIn(16.dp, 120.dp)

/**
 * The one modal frame: a header with back and close, a scrollable body, and an optional footer.
 *
 * On a phone it is a bottom sheet anchored to the bottom edge, in the platform's own style
 * ([ModalSheetStyle]): Material on Android, a grabber and larger corners on iOS. Its height
 * follows the content smoothly, so a multi-step flow grows and shrinks instead of a centered
 * card jumping. On desktop and tablets it is a dialog pinned a fixed distance from the top
 * of the window, so it grows downward between steps and never moves.
 */
@Composable
internal fun LuminaDialogFrame(
    title: @Composable () -> Unit,
    onDismiss: () -> Unit,
    onBack: (() -> Unit)? = null,
    busy: Boolean = false,
    scrollKey: Any? = null,
    fixedHeight: Dp? = null,
    maxPanelWidth: Dp = 520.dp,
    footer: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
    scrollContent: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (com.lumina.ui.security.LocalAppPrivacyLocked.current) return
    DialogHostConstraints { maxWidth, maxHeight ->
        if (presentsAsSheet(maxWidth)) {
            LuminaSheetFrame(
                style = modalSheetStyle,
                windowHeight = maxHeight,
                title = title,
                onDismiss = onDismiss,
                onBack = onBack,
                busy = busy,
                scrollKey = scrollKey,
                fixedHeight = fixedHeight,
                footer = footer,
                modifier = modifier,
                scrollContent = scrollContent,
                content = content,
            )
        } else {
            LuminaCenteredFrame(
                maxWidth = maxWidth,
                maxHeight = maxHeight,
                title = title,
                onDismiss = onDismiss,
                onBack = onBack,
                busy = busy,
                scrollKey = scrollKey,
                fixedHeight = fixedHeight,
                maxPanelWidth = maxPanelWidth,
                footer = footer,
                modifier = modifier,
                scrollContent = scrollContent,
                content = content,
            )
        }
    }
}

/** Height changes between steps: quick, no bounce, and instant when Reduce Motion is on. */
@Composable
private fun Modifier.stepResize(): Modifier = if (reducedMotionRequested()) {
    this
} else {
    animateContentSize(spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow))
}

@Composable
private fun LuminaCenteredFrame(
    maxWidth: Dp,
    maxHeight: Dp,
    title: @Composable () -> Unit,
    onDismiss: () -> Unit,
    onBack: (() -> Unit)?,
    busy: Boolean,
    scrollKey: Any?,
    fixedHeight: Dp?,
    maxPanelWidth: Dp,
    footer: (@Composable () -> Unit)?,
    modifier: Modifier,
    scrollContent: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    val panelWidth = (maxWidth - 32.dp).coerceIn(0.dp, maxPanelWidth)
    val topOffset = dialogTopOffset(maxHeight)
    val panelHeight = (maxHeight - topOffset - 16.dp).coerceAtLeast(120.dp)
    // Properties stay constant: changing them rebuilds the dialog window. Busy state is enforced here instead.
    val currentBusy by rememberUpdatedState(busy)
    val currentDismiss by rememberUpdatedState(onDismiss)
    val reduceMotion = reducedMotionRequested()
    androidx.compose.ui.window.Dialog(
        onDismissRequest = { if (!currentBusy) currentDismiss() },
        properties = remember { androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false) },
    ) {
        val frameFocus = remember { FocusRequester() }
        var frameHasFocus by remember { mutableStateOf(false) }
        // Restore a keyboard target when a focused action disappears. Focus moving
        // between children keeps hasFocus true, preserving editable child autofocus.
        LaunchedEffect(frameHasFocus) {
            if (!frameHasFocus) {
                withFrameNanos { }
                if (!frameHasFocus) frameFocus.requestFocus()
            }
        }
        // The panel hangs from a fixed line near the top of the window: a step that adds a
        // field grows it downward instead of re-centering (and jumping) the whole dialog.
        Box(
            Modifier.fillMaxSize().imePadding().pointerInput(Unit) {
                detectTapGestures { if (!currentBusy) currentDismiss() }
            },
            contentAlignment = Alignment.TopCenter,
        ) {
            val appear = remember { MutableTransitionState(reduceMotion) }.apply { targetState = true }
            AnimatedVisibility(
                visibleState = appear,
                modifier = Modifier.padding(top = topOffset),
                enter = if (reduceMotion) {
                    EnterTransition.None
                } else {
                    fadeIn(tween(140)) + scaleIn(tween(180), initialScale = 0.97f, transformOrigin = TransformOrigin(0.5f, 0f))
                },
            ) {
                Surface(
                    modifier.focusRequester(frameFocus).onFocusChanged { frameHasFocus = it.hasFocus }.width(panelWidth).heightIn(
                        min = fixedHeight?.coerceAtMost(panelHeight) ?: 0.dp,
                        max = fixedHeight?.coerceAtMost(panelHeight) ?: panelHeight,
                    ).pointerInput(Unit) {
                        // Taps on the panel itself never reach the dismissing backdrop.
                        detectTapGestures { }
                    }.onPreviewKeyEvent { event ->
                        if (!busy && event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                            onDismiss()
                            true
                        } else {
                            false
                        }
                    }.focusable(),
                    shape = LuminaCorners.Pane,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 56.dp)
                                .padding(start = if (onBack != null) 4.dp else 20.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (onBack != null) FrameBackButton(onBack, busy)
                            Box(Modifier.weight(1f)) { title() }
                            IconButton(onClick = onDismiss, enabled = !busy) {
                                Icon(OmarchyHomeIcons.Close, stringResource(Res.string.cancel), Modifier.size(LuminaIconSize.Medium))
                            }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                        FrameBody(fixedHeight != null, scrollContent, scrollKey, content)
                        FrameFooter(footer, divider = true)
                    }
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.FrameBody(
    fill: Boolean,
    scrollContent: Boolean,
    scrollKey: Any?,
    content: @Composable ColumnScope.() -> Unit,
    // A sheet's title has no divider under it, so its body starts close to the title it belongs to.
    top: Dp = 20.dp,
) {
    Column(
        // Only the body animates between steps: the header and the footer's actions stay put and
        // visible while the content between them grows or shrinks.
        Modifier.weight(1f, fill = fill)
            .stepResize()
            .then(if (scrollContent) Modifier.verticalScroll(key(scrollKey) { rememberScrollState() }) else Modifier)
            .padding(start = 20.dp, end = 20.dp, top = top, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        content = content,
    )
}

/**
 * The footer node always exists and only its contents change. Adding or removing it while
 * the page content also changes corrupts the dialog's layout tree.
 */
@Composable
private fun FrameFooter(footer: (@Composable () -> Unit)?, divider: Boolean) {
    val dividerColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
    Box(
        Modifier.fillMaxWidth()
            .then(
                if (footer != null) {
                    Modifier
                        .then(
                            if (divider) {
                                Modifier.drawBehind { drawLine(dividerColor, Offset(0f, 0.5f), Offset(size.width, 0.5f), 1f) }
                            } else {
                                Modifier
                            },
                        )
                        .padding(horizontal = 20.dp, vertical = 12.dp)
                } else {
                    Modifier
                },
            ),
        contentAlignment = Alignment.CenterEnd,
    ) {
        // Every action in a footer gets the shared 48dp height, whoever built the footer.
        if (footer != null) {
            androidx.compose.runtime.CompositionLocalProvider(LocalModalFooter provides true) { footer() }
        }
    }
}

/** True inside a modal footer; [OmarchyButton] and friends apply [modalAction] there. */
internal val LocalModalFooter = androidx.compose.runtime.staticCompositionLocalOf { false }

/** A confirmation is narrower than a form: short copy reads better in a tighter column. */
internal val ConfirmationPanelWidth = 440.dp

@Composable
private fun FrameBackButton(onBack: () -> Unit, busy: Boolean) {
    IconButton(onClick = onBack, enabled = !busy) {
        Icon(OmarchyHomeIcons.Back, stringResource(Res.string.back), Modifier.size(LuminaIconSize.Medium))
    }
}

/**
 * A phone's modal: anchored to the bottom edge, dragged down (or the scrim tapped, or Back)
 * to dismiss, and as tall as its content up to just below the status bar.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LuminaSheetFrame(
    style: ModalSheetStyle,
    windowHeight: Dp,
    title: @Composable () -> Unit,
    onDismiss: () -> Unit,
    onBack: (() -> Unit)?,
    busy: Boolean,
    scrollKey: Any?,
    fixedHeight: Dp?,
    footer: (@Composable () -> Unit)?,
    modifier: Modifier,
    scrollContent: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    val currentBusy by rememberUpdatedState(busy)
    val currentDismiss by rememberUpdatedState(onDismiss)
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { it != SheetValue.Hidden || !currentBusy },
    )
    val scope = rememberCoroutineScope()

    // The close button slides the sheet away before the caller forgets it.
    fun close() {
        if (currentBusy) return
        scope.launch { sheetState.hide() }.invokeOnCompletion { if (!sheetState.isVisible) currentDismiss() }
    }
    val cupertino = style == ModalSheetStyle.Cupertino
    val corner = if (cupertino) 38.dp else 28.dp
    // Below the status bar, with a sliver of the screen behind still showing, like the system's own
    // sheets. The sheet pads itself above the keyboard and home indicator, so those come off too:
    // otherwise a keyboard pushes a full sheet's top under the status bar.
    val density = androidx.compose.ui.platform.LocalDensity.current
    val statusBar = with(density) { WindowInsets.statusBars.getTop(this).toDp() }
    val bottomInset = with(density) { WindowInsets.safeDrawing.getBottom(this).toDp() }
    val topGap = statusBar.coerceAtLeast(24.dp) + if (cupertino) 12.dp else 8.dp
    // The handle sits above this column, so its height comes off too.
    val handleHeight = if (cupertino) 13.dp else 22.dp
    val maxSheetHeight = (windowHeight - topGap - bottomInset - handleHeight).coerceAtLeast(160.dp)
    ModalBottomSheet(
        onDismissRequest = { if (!currentBusy) currentDismiss() },
        sheetState = sheetState,
        modifier = modifier,
        sheetGesturesEnabled = !busy,
        shape = RoundedCornerShape(topStart = corner, topEnd = corner),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        tonalElevation = 0.dp,
        dragHandle = { SheetHandle(cupertino) },
    ) {
        Column(
            Modifier.fillMaxWidth()
                .heightIn(
                    min = fixedHeight?.coerceAtMost(maxSheetHeight) ?: 0.dp,
                    max = fixedHeight?.coerceAtMost(maxSheetHeight) ?: maxSheetHeight,
                ),
        ) {
            if (cupertino) {
                // iOS: a centered title between Back and a round close button, as in system sheets.
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                        if (onBack != null) FrameBackButton(onBack, busy)
                    }
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { title() }
                    Box(Modifier.size(48.dp).semantics { traversalIndex = 1f }, contentAlignment = Alignment.Center) {
                        IconButton(onClick = ::close, enabled = !busy) {
                            Box(
                                Modifier.size(30.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHighest),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(OmarchyHomeIcons.Close, stringResource(Res.string.cancel), Modifier.size(LuminaIconSize.Small))
                            }
                        }
                    }
                }
            } else {
                // Material: the handle dismisses (and says so to TalkBack); the title starts the sheet.
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .padding(start = if (onBack != null) 4.dp else 20.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (onBack != null) FrameBackButton(onBack, busy)
                    Box(Modifier.weight(1f)) { title() }
                    IconButton(onClick = ::close, enabled = !busy) {
                        Icon(OmarchyHomeIcons.Close, stringResource(Res.string.cancel), Modifier.size(LuminaIconSize.Medium))
                    }
                }
            }
            FrameBody(fixedHeight != null, scrollContent, scrollKey, content, top = 4.dp)
            FrameFooter(footer, divider = true)
        }
    }
}

/** Material's 32×4 drag handle, or iOS's 36×5 grabber. */
@Composable
private fun SheetHandle(cupertino: Boolean) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (cupertino) 0.3f else 0.4f)
    Box(
        Modifier.fillMaxWidth().padding(top = if (cupertino) 6.dp else 12.dp, bottom = if (cupertino) 2.dp else 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(width = if (cupertino) 36.dp else 32.dp, height = if (cupertino) 5.dp else 4.dp)
                .clip(CircleShape)
                .background(color),
        )
    }
}

/**
 * The modal frame's look without the modality: the same card, header, body and footer, laid
 * out in place. For a state that belongs to a screen (a session that is still connecting)
 * but should read exactly like the dialog that shows the same state elsewhere.
 */
@Composable
internal fun LuminaInlinePanel(
    title: String?,
    modifier: Modifier = Modifier,
    maxWidth: Dp = 420.dp,
    footer: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier.widthIn(max = maxWidth).fillMaxWidth(),
        shape = LuminaCorners.Pane,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column {
            if (title != null) {
                Box(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 20.dp), contentAlignment = Alignment.CenterStart) {
                    Text(title, style = modalTitleStyle(), maxLines = 2)
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
            }
            Column(Modifier.stepResize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp), content = content)
            FrameFooter(footer, divider = true)
        }
    }
}

/** Every modal's title: one size and weight, whichever frame draws it. */
@Composable
internal fun modalTitleStyle() = MaterialTheme.typography.titleMedium.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Medium)

/** The platform sheet's top corners, for the few sheets that build their own content. */
@Composable
internal fun luminaSheetShape(): androidx.compose.ui.graphics.Shape {
    val corner = if (modalSheetStyle == ModalSheetStyle.Cupertino) 38.dp else 28.dp
    return RoundedCornerShape(topStart = corner, topEnd = corner)
}

/** The platform sheet's handle (Material's drag handle or iOS's grabber), for those same sheets. */
@Composable
internal fun LuminaSheetDragHandle() = SheetHandle(modalSheetStyle == ModalSheetStyle.Cupertino)
