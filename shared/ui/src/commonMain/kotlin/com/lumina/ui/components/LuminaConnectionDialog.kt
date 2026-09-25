package com.lumina.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.input.key.*
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.lumina.ui.res.*
import com.lumina.ui.components.home.OmarchyHomeIcons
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
            Surface(
                modifier.imePadding().width(panelWidth).heightIn(min = fixedHeight?.coerceAtMost(panelHeight) ?: 0.dp, max = fixedHeight?.coerceAtMost(panelHeight) ?: panelHeight).onPreviewKeyEvent { event ->
                    if (!busy && event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                        onDismiss()
                        true
                    } else false
                },
                shape = RoundedCornerShape(4.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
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
                        ).verticalScroll(key(scrollKey) { rememberScrollState() }).padding(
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

/** External labels remain visible; the label and field both expose the same accessible name. */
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
) {
    val focus = focusRequester ?: remember { FocusRequester() }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp, letterSpacing = 0.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.clickable(enabled = enabled) { focus.requestFocus() },
        )
        OutlinedTextField(
            value, onValueChange,
            // Never toggle `enabled`: disabling a focused field crashes Compose's style engine.
            // A busy form becomes read-only and dimmed, and says so to accessibility services.
            modifier = Modifier.fillMaxWidth().focusRequester(focus).alpha(if (enabled) 1f else 0.6f).semantics {
                contentDescription = label
                if (!enabled) disabled()
            },
            trailingIcon = trailingIcon,
            placeholder = placeholder, singleLine = singleLine, readOnly = !enabled, minLines = minLines, maxLines = maxLines,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, letterSpacing = 0.sp),
            shape = RoundedCornerShape(4.dp),
            colors = omarchyTextFieldColors(),
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions ?: KeyboardActions(onDone = { onSubmit?.invoke() }, onGo = { onSubmit?.invoke() }),
            visualTransformation = visualTransformation,
            isError = isError,
        )
        supportingText?.invoke()
    }
}

/** Form boundaries use the control outline, not the decorative divider or a translucent surface. */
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
