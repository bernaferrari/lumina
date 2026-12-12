package com.lumina.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.lumina.ui.res.*
import com.lumina.ui.theme.LuminaCorners
import org.jetbrains.compose.resources.stringResource

internal fun supportCodeDigits(value: String): String? = value.filterNot { it.isWhitespace() || it == '-' }.takeIf { digits ->
    digits.length == 6 && digits.all { it in '0'..'9' }
}

/** One-time code from the person sharing their screen. */
@Composable
fun LuminaSupportCodeConnectCard(
    onConnect: (String) -> Unit,
    modifier: Modifier = Modifier,
    embedded: Boolean = false,
    busy: Boolean = false,
    error: String? = null,
    initialCode: String = "",
) {
    var code by remember(initialCode) { mutableStateOf(initialCode) }
    val digits = supportCodeDigits(code)
    val invalid = code.any { it !in '0'..'9' } || code.length > 6
    var errorDismissed by remember(error) { mutableStateOf(false) }
    val visibleError = if (invalid) {
        stringResource(Res.string.msg_enter_the_6_digit_support_code)
    } else {
        error.takeUnless {
            code.isBlank() ||
                errorDismissed ||
                busy
        }
    }
    fun submit() {
        if (!busy && digits != null) {
            errorDismissed = false
            onConnect(digits)
        }
    }
    val content: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (!embedded) {
                Text(
                    text = stringResource(Res.string.ui_connect_with_a_support_code_4a8861),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Text(
                text = stringResource(Res.string.ui_enter_the_6_digit_code_they_see_while_sharing_no_81c968),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val focus = remember { FocusRequester() }
            val startTyping = remember { embedded && initialCode.isEmpty() && !busy }
            if (startTyping) FocusForTextEntry(focus)
            ConnectionFormField(
                focusRequester = focus,
                autoFocus = !embedded,
                value = code,
                onValueChange = {
                    if (!busy) {
                        code = it.filterNot { character -> character.isWhitespace() || character == '-' }
                        errorDismissed = true
                    }
                },
                enabled = !busy,
                isError = visibleError != null,
                supportingText = visibleError?.let { { FormFieldHint(it, isError = true) } },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                showLabel = !embedded,
                label = stringResource(Res.string.ux_support_code_title),
                placeholder = { Text(stringResource(Res.string.ui_6_digit_code_0d1fa0)) },
                keyboardOptions =
                KeyboardOptions(
                    keyboardType = KeyboardType.Number,
                    imeAction = ImeAction.Go,
                    autoCorrectEnabled = false,
                ),
                onSubmit = ::submit,
            )
            OmarchyButton(
                onClick = ::submit,
                enabled = !busy && digits != null,
                shape = LuminaCorners.Pane,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text(stringResource(if (busy) Res.string.common_connecting else Res.string.connect))
            }
        }
    }
    if (embedded) {
        content()
    } else {
        LuminaExpressiveSurface(modifier = modifier) { content() }
    }
}
