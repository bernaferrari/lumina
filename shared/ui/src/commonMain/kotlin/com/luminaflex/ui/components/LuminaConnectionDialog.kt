package com.luminaflex.ui.components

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
import androidx.compose.ui.input.key.*
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.luminaflex.ui.res.*
import com.luminaflex.ui.components.home.OmarchyHomeIcons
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
) {
    DialogHostConstraints { maxWidth, maxHeight ->
        val panelWidth = (maxWidth - 32.dp).coerceIn(0.dp, maxPanelWidth)
        val panelHeight = (maxHeight - 32.dp).coerceAtLeast(120.dp)
        Dialog(
            onDismissRequest = { if (!busy) onDismiss() },
            properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = !busy, dismissOnClickOutside = !busy),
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
                        Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, top = 12.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (onBack != null) {
                            IconButton(onClick = onBack, enabled = !busy) {
                                Icon(OmarchyHomeIcons.Back, stringResource(Res.string.back), Modifier.size(20.dp))
                            }
                        }
                        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        IconButton(onClick = onDismiss, enabled = !busy) {
                            Icon(OmarchyHomeIcons.Close, stringResource(Res.string.cancel), Modifier.size(20.dp))
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))
                    Column(
                        Modifier.weight(
                            1f,
                            fill = fixedHeight != null,
                        ).verticalScroll(key(scrollKey) { rememberScrollState() }).padding(
                            start = 22.dp,
                            end = 22.dp,
                            top = 20.dp,
                            bottom = if (footer == null) 22.dp else 12.dp,
                        ),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                        content = content,
                    )
                    if (footer != null) {
                        Box(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp)) { footer() }
                    }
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
        Text(label, style = MaterialTheme.typography.labelLarge, modifier = Modifier.clickable(enabled = enabled) { focus.requestFocus() })
        OutlinedTextField(
            value, onValueChange,
            modifier = Modifier.fillMaxWidth().focusRequester(focus).semantics { contentDescription = label },
            trailingIcon = trailingIcon,
            placeholder = placeholder, singleLine = singleLine, enabled = enabled, minLines = minLines, maxLines = maxLines,
            textStyle = MaterialTheme.typography.bodyLarge,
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
