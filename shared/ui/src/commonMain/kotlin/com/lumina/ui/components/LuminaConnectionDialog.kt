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
            placeholder = placeholder.besideCaret(), singleLine = singleLine, readOnly = !enabled, minLines = minLines, maxLines = maxLines,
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
            placeholder = placeholder.besideCaret(), leadingIcon = leadingIcon, trailingIcon = trailingIcon,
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

/**
 * The caret of an empty, focused field is drawn where the text starts. Nudging the placeholder
 * past it keeps the caret beside the hint's first glyph instead of on top of it.
 */
private fun (@Composable () -> Unit)?.besideCaret(): (@Composable () -> Unit)? {
    val hint = this ?: return null
    return { Box(Modifier.padding(start = 3.dp)) { hint() } }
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
 * A session tool (keyboard, files, displays...). The shared modal frame: centred over the
 * picture on desktop and tablets, a bottom sheet on phones. [content] is laid out in a
 * scrolling column either way, so it must not scroll itself.
 */
@Composable
fun LuminaToolSheet(
    title: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    maxPanelWidth: Dp = 560.dp,
    footer: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) = LuminaConnectionDialog(
    title = title,
    onDismiss = onDismiss,
    maxPanelWidth = maxPanelWidth,
    footer = footer,
    modifier = modifier,
    content = content,
)
