package com.lumina.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.stringResource

/** A bounded connection form with its dismiss and primary action always reachable. */
@Composable
fun LuminaConnectionDialog(
    title: String,
    onDismiss: () -> Unit,
    onBack: (() -> Unit)? = null,
    busy: Boolean = false,
    scrollKey: Any? = null,
    fixedHeight: Dp? = null,
    maxPanelWidth: Dp = 520.dp,
    footer: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) = LuminaDialogFrame(
    title = {
        Text(
            title,
            style = MaterialTheme.typography.titleMedium.copy(fontSize = 15.sp, lineHeight = 20.sp, letterSpacing = 0.sp),
            fontWeight = FontWeight.Medium,
            maxLines = 2,
        )
    },
    onDismiss = onDismiss, onBack = onBack, busy = busy, scrollKey = scrollKey, fixedHeight = fixedHeight,
    maxPanelWidth = maxPanelWidth, footer = footer, modifier = modifier, content = content,
)

/** The one dialog frame: header with back and close, scrollable body, and an optional footer bar. */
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
    DialogHostConstraints { maxWidth, maxHeight ->
        val panelWidth = (maxWidth - 32.dp).coerceIn(0.dp, maxPanelWidth)
        val panelHeight = (maxHeight - 32.dp).coerceAtLeast(120.dp)
        // Properties stay constant: changing them rebuilds the dialog window. Busy state is enforced here instead.
        val currentBusy by rememberUpdatedState(busy)
        val currentDismiss by rememberUpdatedState(onDismiss)
        Dialog(
            onDismissRequest = { if (!currentBusy) currentDismiss() },
            properties = remember { DialogProperties(usePlatformDefaultWidth = false) },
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
            Surface(
                modifier.focusRequester(frameFocus).onFocusChanged { frameHasFocus = it.hasFocus }.imePadding().width(panelWidth).heightIn(
                    min = fixedHeight?.coerceAtMost(panelHeight) ?: 0.dp,
                    max =
                    fixedHeight?.coerceAtMost(panelHeight) ?: panelHeight,
                ).onPreviewKeyEvent { event ->
                    if (!busy && event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                        onDismiss()
                        true
                    } else {
                        false
                    }
                }.focusable(),
                shape = RoundedCornerShape(4.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                contentColor = MaterialTheme.colorScheme.onSurface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 56.dp)
                            .padding(start = if (onBack != null) 6.dp else 20.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (onBack != null) {
                            IconButton(onClick = onBack, enabled = !busy) {
                                Icon(OmarchyHomeIcons.Back, stringResource(Res.string.back), Modifier.size(18.dp))
                            }
                        }
                        Box(Modifier.weight(1f)) { title() }
                        IconButton(onClick = onDismiss, enabled = !busy) {
                            Icon(OmarchyHomeIcons.Close, stringResource(Res.string.cancel), Modifier.size(18.dp))
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                    Column(
                        Modifier.weight(
                            1f,
                            fill = fixedHeight != null,
                        ).then(if (scrollContent) Modifier.verticalScroll(key(scrollKey) { rememberScrollState() }) else Modifier).padding(
                            start = 20.dp,
                            end = 20.dp,
                            top = 20.dp,
                            bottom = 20.dp,
                        ),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                        content = content,
                    )
                    // The footer node always exists and only its contents change. Adding or removing it
                    // while the page content also changes corrupts the dialog's layout tree.
                    val dividerColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                    Box(
                        Modifier.fillMaxWidth()
                            .then(
                                if (footer != null) {
                                    Modifier.drawBehind { drawLine(dividerColor, Offset(0f, 0.5f), Offset(size.width, 0.5f), 1f) }
                                        .padding(horizontal = 20.dp, vertical = 12.dp)
                                } else {
                                    Modifier
                                },
                            ),
                        contentAlignment = Alignment.CenterEnd,
                    ) { footer?.invoke() }
                }
            }
        }
    }
}

/**
 * The app's one text field. The label sits above the field and names it for accessibility;
 * pass [showLabel] = false where the context already names it (a search box, a dialog title).
 * [fieldModifier] reaches the input itself, for key handling.
 */
@Composable
fun ConnectionFormField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: (@Composable () -> Unit)? = null,
    singleLine: Boolean = true,
    enabled: Boolean = true,
    minLines: Int = 1,
    maxLines: Int = Int.MAX_VALUE,
    keyboardOptions: KeyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
    visualTransformation: VisualTransformation = VisualTransformation.None,
    isError: Boolean = false,
    supportingText: (@Composable () -> Unit)? = null,
    onSubmit: (() -> Unit)? = null,
    focusRequester: FocusRequester? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    keyboardActions: KeyboardActions? = null,
    leadingIcon: (@Composable () -> Unit)? = null,
    showLabel: Boolean = true,
    fieldModifier: Modifier = Modifier,
    colors: TextFieldColors = omarchyTextFieldColors(),
    autoFocus: Boolean = false,
) {
    FormFieldFrame(label, showLabel, enabled, focusRequester, supportingText, modifier, autoFocus) { inputModifier ->
        OutlinedTextField(
            value, onValueChange,
            modifier = inputModifier.then(fieldModifier),
            leadingIcon = leadingIcon, trailingIcon = trailingIcon,
            placeholder = placeholder, singleLine = singleLine, readOnly = !enabled, minLines = minLines, maxLines = maxLines,
            textStyle = formFieldTextStyle(), shape = RoundedCornerShape(4.dp), colors = colors,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions ?: KeyboardActions(onDone = { onSubmit?.invoke() }, onGo = { onSubmit?.invoke() }),
            visualTransformation = visualTransformation,
            isError = isError,
        )
    }
}

/** [ConnectionFormField] for a [TextFieldValue], when the caller controls the selection. */
@Composable
fun ConnectionFormField(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    keyboardOptions: KeyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
    onSubmit: (() -> Unit)? = null,
    focusRequester: FocusRequester? = null,
    showLabel: Boolean = true,
    fieldModifier: Modifier = Modifier,
    autoFocus: Boolean = false,
    placeholder: (@Composable () -> Unit)? = null,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    keyboardActions: KeyboardActions? = null,
    colors: TextFieldColors = omarchyTextFieldColors(),
) {
    FormFieldFrame(label, showLabel, enabled, focusRequester, null, modifier, autoFocus) { inputModifier ->
        OutlinedTextField(
            value, onValueChange,
            modifier = inputModifier.then(fieldModifier),
            placeholder = placeholder, leadingIcon = leadingIcon, trailingIcon = trailingIcon,
            singleLine = true, readOnly = !enabled,
            textStyle = formFieldTextStyle(), shape = RoundedCornerShape(4.dp), colors = colors,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions ?: KeyboardActions(onDone = { onSubmit?.invoke() }, onGo = { onSubmit?.invoke() }),
        )
    }
}

/** A search box: magnifier, a clear button once there's a query, and no visible label. */
@Composable
fun LuminaSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String = label,
    focusRequester: FocusRequester? = null,
    fieldModifier: Modifier = Modifier,
    onSubmit: (() -> Unit)? = null,
    colors: TextFieldColors = omarchyTextFieldColors(),
    autoFocus: Boolean = false,
) {
    val focus = focusRequester ?: remember { FocusRequester() }
    // Text set from outside (a seeded or cleared search) puts the cursor at its end,
    // so the next key extends the query instead of landing in front of it.
    var field by remember { mutableStateOf(TextFieldValue(query, TextRange(query.length))) }
    if (field.text != query) field = TextFieldValue(query, TextRange(query.length))
    ConnectionFormField(
        field,
        {
            field = it
            if (it.text != query) onQueryChange(it.text)
        },
        label, modifier,
        placeholder = { Text(placeholder, maxLines = 1) },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { onSubmit?.invoke() }),
        focusRequester = focus,
        leadingIcon = { Icon(OmarchyHomeIcons.Search, null, Modifier.size(18.dp)) },
        trailingIcon = if (query.isEmpty()) {
            null
        } else {
            {
                IconButton(onClick = {
                    onQueryChange("")
                    focus.requestFocus()
                }) { Icon(OmarchyHomeIcons.Close, stringResource(Res.string.home_search_clear), Modifier.size(18.dp)) }
            }
        },
        showLabel = false,
        fieldModifier = fieldModifier,
        colors = colors,
        autoFocus = autoFocus,
    )
}

/** The line under a field: a hint, or what's wrong with the value when [isError]. */
@Composable
fun FormFieldHint(text: String, isError: Boolean = false) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 17.sp, letterSpacing = 0.sp),
        color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun formFieldTextStyle() = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, letterSpacing = 0.sp)

// Inline so the field is composed exactly as if written in place: no separately
// remembered lambda that could hold on to a caller's earlier callbacks.
@Composable
private inline fun FormFieldFrame(
    label: String,
    showLabel: Boolean,
    enabled: Boolean,
    focusRequester: FocusRequester?,
    noinline supportingText: (@Composable () -> Unit)?,
    modifier: Modifier,
    autoFocus: Boolean,
    field: @Composable (Modifier) -> Unit,
) {
    val focus = focusRequester ?: remember { FocusRequester() }
    if (autoFocus) {
        val inputMode = androidx.compose.ui.platform.LocalInputModeManager.current
        LaunchedEffect(Unit) {
            // Type straight away with a keyboard; on touch screens wait for a tap so the
            // on-screen keyboard doesn't cover the dialog before it's been read.
            if (!com.lumina.ui.platform.prefersOnScreenKeyboard || inputMode.inputMode == androidx.compose.ui.input.InputMode.Keyboard) {
                withFrameNanos { }
                runCatching { focus.requestFocus() }
            }
        }
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(7.dp)) {
        if (showLabel) {
            Text(
                label,
                style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp, letterSpacing = 0.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                // Activating the caption moves focus into its field.
                modifier = Modifier.clickable(enabled = enabled, role = Role.Button) { focus.requestFocus() },
            )
        }
        // Never toggle `enabled`: disabling a focused field crashes Compose's style engine.
        // A busy form becomes read-only and dimmed, and says so to accessibility services.
        field(
            Modifier.fillMaxWidth().focusRequester(focus).alpha(if (enabled) 1f else 0.6f).semantics {
                contentDescription = label
                if (!enabled) disabled()
            },
        )
        supportingText?.invoke()
    }
}

/** Form boundaries use the control outline, not the decorative divider or a translucent surface. */
/**
 * A search field that is the top row of a framed surface (a palette, a panel), not a box
 * inside it: no outline and no fill, so the surface has one border, not two.
 */
@Composable
fun bareSearchFieldColors(): TextFieldColors = omarchyTextFieldColors().copy(
    focusedIndicatorColor = Color.Transparent,
    unfocusedIndicatorColor = Color.Transparent,
    disabledIndicatorColor = Color.Transparent,
    focusedContainerColor = Color.Transparent,
    unfocusedContainerColor = Color.Transparent,
    disabledContainerColor = Color.Transparent,
)

/** A search box inside a framed panel: a soft fill instead of a second outline. */
@Composable
fun filledSearchFieldColors(): TextFieldColors = omarchyTextFieldColors().copy(
    focusedIndicatorColor = Color.Transparent,
    unfocusedIndicatorColor = Color.Transparent,
    disabledIndicatorColor = Color.Transparent,
)

@Composable
fun omarchyTextFieldColors(): TextFieldColors {
    val colors = MaterialTheme.colorScheme
    return OutlinedTextFieldDefaults.colors(
        focusedTextColor = colors.onSurface,
        unfocusedTextColor = colors.onSurface,
        errorTextColor = colors.onSurface,
        focusedContainerColor = colors.surfaceContainer,
        unfocusedContainerColor = colors.surfaceContainer,
        errorContainerColor = colors.surfaceContainer,
        focusedBorderColor = colors.primary,
        unfocusedBorderColor = colors.outline,
        focusedPlaceholderColor = colors.onSurfaceVariant,
        unfocusedPlaceholderColor = colors.onSurfaceVariant,
        errorPlaceholderColor = colors.onSurfaceVariant,
        focusedLeadingIconColor = colors.primary,
        unfocusedLeadingIconColor = colors.onSurfaceVariant,
        focusedTrailingIconColor = colors.onSurfaceVariant,
        unfocusedTrailingIconColor = colors.onSurfaceVariant,
        cursorColor = colors.primary,
    )
}

/**
 * A session tool (keyboard, files, displays...). On desktop it opens in the shared dialog
 * frame, centred over the picture; on touch devices it rises as a bottom sheet with the same
 * header. [content] is laid out in a scrolling column either way, so it must not scroll itself.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LuminaToolSheet(
    title: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    maxPanelWidth: Dp = 560.dp,
    footer: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (!com.lumina.ui.platform.prefersOnScreenKeyboard) {
        LuminaConnectionDialog(
            title = title,
            onDismiss = onDismiss,
            maxPanelWidth = maxPanelWidth,
            footer = footer,
            modifier = modifier,
            content = content,
        )
        return
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        tonalElevation = 0.dp,
        dragHandle = null,
        modifier = modifier,
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 20.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                title,
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium.copy(fontSize = 15.sp, lineHeight = 20.sp, letterSpacing = 0.sp),
                fontWeight = FontWeight.Medium,
                maxLines = 2,
            )
            IconButton(onClick = onDismiss) { Icon(OmarchyHomeIcons.Close, stringResource(Res.string.cancel), Modifier.size(18.dp)) }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).imePadding().padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            content = content,
        )
        if (footer != null) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
            Box(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp), contentAlignment = Alignment.CenterEnd) { footer() }
        }
    }
}
