package com.lumina.ui.security

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.lumina.ui.components.ConnectionFormField
import com.lumina.ui.components.FormFieldHint
import com.lumina.ui.components.LuminaDialogText
import com.lumina.ui.components.LuminaExpressiveDialog
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SetPinDialog(visible: Boolean, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    val l10nPinMustBeAt = stringResource(Res.string.app_pin_must_be_at_least_4)
    val l10nEnterThePinAgain = stringResource(Res.string.app_enter_the_pin_again)
    val l10nPinsDoNotMatch = stringResource(Res.string.app_pins_do_not_match)
    val l10nSave = stringResource(Res.string.common_save)
    var pin by remember(visible) { mutableStateOf("") }
    var confirm by remember(visible) { mutableStateOf("") }
    var validationRequested by remember(visible) { mutableStateOf(false) }
    val confirmFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val validationError =
        if (!validationRequested) {
            null
        } else {
            when {
                pin.length < 4 -> l10nPinMustBeAt
                confirm.isBlank() -> l10nEnterThePinAgain
                pin != confirm -> l10nPinsDoNotMatch
                else -> null
            }
        }

    fun submit() {
        validationRequested = true
        val nextError = when {
            pin.length < 4 -> l10nPinMustBeAt
            confirm.isBlank() -> l10nEnterThePinAgain
            pin != confirm -> l10nPinsDoNotMatch
            else -> null
        }
        if (nextError == null) {
            focusManager.clearFocus()
            onConfirm(pin)
            onDismiss()
        }
    }

    LuminaExpressiveDialog(
        visible = visible,
        onDismiss = onDismiss,
        title = stringResource(Res.string.ui_create_a_pin_20c3e3),
        modifier = Modifier.widthIn(max = 420.dp),
        confirmLabel = l10nSave,
        confirmEnabled = true,
        onConfirm = ::submit,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            LuminaDialogText(stringResource(Res.string.ui_pick_4_12_digits_you_ll_enter_this_when_you_open_4e1285))
            ConnectionFormField(
                autoFocus = true,
                value = pin,
                onValueChange = { pin = normalizePinEntry(it) },
                label = stringResource(Res.string.ui_pin_3adadd),
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Next),
                keyboardActions = KeyboardActions(onNext = { confirmFocus.requestFocus() }),
            )
            ConnectionFormField(
                value = confirm,
                onValueChange = { confirm = normalizePinEntry(it) },
                label = stringResource(Res.string.ui_confirm_pin_96b309),
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
                onSubmit = ::submit,
                focusRequester = confirmFocus,
                isError = validationError != null,
                supportingText = validationError?.let { { FormFieldHint(it, isError = true) } },
            )
        }
    }
}

/** Decimal keyboards and pasted digits use the same ASCII representation as the keypad. */
internal fun normalizePinEntry(value: String): String =
    value.mapNotNull { it.digitToIntOrNull()?.let { digit -> '0' + digit } }.take(12).joinToString("")
