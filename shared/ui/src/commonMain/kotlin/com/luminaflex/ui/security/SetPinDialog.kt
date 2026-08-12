package com.luminaflex.ui.security

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.luminaflex.ui.components.LuminaExpressiveDialog

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SetPinDialog(visible: Boolean, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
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
                pin.length < 4 -> "PIN must be at least 4 digits"
                confirm.isBlank() -> "Enter the PIN again"
                pin != confirm -> "PINs do not match"
                else -> null
            }
        }

    fun submit() {
        validationRequested = true
        val nextError = when {
            pin.length < 4 -> "PIN must be at least 4 digits"
            confirm.isBlank() -> "Enter the PIN again"
            pin != confirm -> "PINs do not match"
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
        title = "Create a PIN",
        modifier = Modifier.widthIn(max = 420.dp),
        confirmLabel = "Save",
        confirmEnabled = true,
        onConfirm = ::submit,
    ) {
        Column {
            Text(
                text = "Pick 4–12 digits. You'll enter this when you open LuminaFlex.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(12.dp))
            Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(2.dp)) {
                TextField(
                    value = pin,
                    onValueChange = {
                        pin = it.filter(Char::isDigit).take(12)
                    },
                    label = { Text("PIN") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { confirmFocus.requestFocus() }),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().height(64.dp),
                    shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp, bottomStart = 6.dp, bottomEnd = 6.dp),
                    colors = pinFieldColors(),
                )
                TextField(
                    value = confirm,
                    onValueChange = {
                        confirm = it.filter(Char::isDigit).take(12)
                    },
                    label = { Text("Confirm PIN") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().height(64.dp).focusRequester(confirmFocus),
                    shape = RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp, bottomStart = 24.dp, bottomEnd = 24.dp),
                    colors = pinFieldColors(),
                )
            }
            validationError?.let {
                Spacer(modifier = Modifier.height(8.dp))
                Text(text = it, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun pinFieldColors() = TextFieldDefaults.colors(
    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
    focusedIndicatorColor = Color.Transparent,
    unfocusedIndicatorColor = Color.Transparent,
)
