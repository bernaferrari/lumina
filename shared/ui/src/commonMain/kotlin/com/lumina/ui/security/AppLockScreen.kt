package com.lumina.ui.security

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.lumina.ui.components.OmarchyAlertDialog
import com.lumina.ui.components.OmarchyButton
import com.lumina.ui.components.OmarchyFilledTonalButton
import com.lumina.ui.components.OmarchyOutlinedButton
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.res.*
import com.lumina.ui.theme.LuminaIconSize
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

@Composable
fun AppLockScreen(
    title: String = stringResource(Res.string.ux_app_pin),
    subtitle: String = stringResource(Res.string.ux_app_pin_subtitle),
    biometricAvailable: Boolean,
    biometricEnabled: Boolean,
    onUnlock: (String) -> Boolean,
    onBiometricUnlock: (suspend () -> Boolean)?,
    onUnlocked: () -> Unit,
) {
    var help by remember { mutableStateOf(false) }
    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var biometricInProgress by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val incorrectPin = stringResource(Res.string.app_lock_incorrect_pin)
    val biometricCanceled = stringResource(Res.string.app_lock_biometric_canceled)
    val focusRequester = remember { FocusRequester() }

    fun submitPin() {
        if (pin.length < 4) return
        if (onUnlock(pin)) {
            onUnlocked()
        } else {
            error = incorrectPin
            pin = ""
        }
    }

    fun requestBiometrics(showFailure: Boolean) {
        val authenticate = onBiometricUnlock ?: return
        if (biometricInProgress) return
        scope.launch {
            biometricInProgress = true
            val succeeded = authenticate()
            biometricInProgress = false
            if (succeeded) {
                onUnlocked()
            } else if (showFailure) {
                error = biometricCanceled
            }
        }
    }

    LaunchedEffect(biometricAvailable, biometricEnabled) {
        focusRequester.requestFocus()
        if (biometricAvailable && biometricEnabled) requestBiometrics(showFailure = false)
    }

    if (help) {
        OmarchyAlertDialog(
            onDismissRequest = { help = false },
            title = { Text(stringResource(Res.string.ux_unlock_help)) },
            text = { Text(stringResource(Res.string.ux_unlock_help_body)) },
            confirmButton = { OmarchyTextButton(onClick = { help = false }) { Text(stringResource(Res.string.done)) } },
        )
    }
    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier =
            Modifier
                .fillMaxSize()
                .focusRequester(focusRequester)
                .focusable()
                .onKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                    val digit = event.key.pinDigit()
                    when {
                        digit != null -> {
                            if (pin.length < 12) pin += digit
                            error = null
                            true
                        }
                        event.key == Key.Backspace || event.key == Key.Delete -> {
                            if (pin.isNotEmpty()) pin = pin.dropLast(1)
                            error = null
                            true
                        }
                        event.key == Key.Enter || event.key == Key.NumPadEnter -> {
                            submitPin()
                            true
                        }
                        else -> false
                    }
                }
                .safeDrawingPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 28.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(
                imageVector = com.lumina.ui.components.home.OmarchyHomeIcons.Lock,
                contentDescription = null,
                modifier = Modifier.size(48.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(modifier = Modifier.height(16.dp))
            Text(text = title, style = MaterialTheme.typography.headlineSmall)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(24.dp))
            com.lumina.ui.components.ConnectionFormField(
                value = pin,
                // Preserve legacy non-ASCII PINs for entry/paste; new PINs are normalized at creation.
                onValueChange = {
                    pin = it.filter(Char::isDigit).take(12)
                    error = null
                },
                label = stringResource(Res.string.ui_pin_3adadd),
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword,
                    imeAction = androidx.compose.ui.text.input.ImeAction.Done,
                ),
                onSubmit = ::submitPin,
            )
            error?.let {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = it,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Spacer(modifier = Modifier.height(24.dp))
            PinKeypad(
                onDigit = { digit ->
                    if (pin.length < 12) pin += digit
                    error = null
                },
                onBackspace = {
                    if (pin.isNotEmpty()) pin = pin.dropLast(1)
                    error = null
                },
            )
            Spacer(modifier = Modifier.height(20.dp))
            OmarchyButton(
                onClick = ::submitPin,
                enabled = pin.length >= 4,
            ) {
                Text(stringResource(Res.string.ui_unlock_4ac709))
            }
            OmarchyTextButton(onClick = { help = true }) { Text(stringResource(Res.string.ux_unlock_help)) }
            if (biometricAvailable && biometricEnabled && onBiometricUnlock != null) {
                Spacer(modifier = Modifier.height(12.dp))
                OmarchyFilledTonalButton(
                    onClick = { requestBiometrics(showFailure = true) },
                    enabled = !biometricInProgress,
                ) {
                    Icon(
                        com.lumina.ui.components.home.OmarchyHomeIcons.Fingerprint,
                        contentDescription = null,
                        modifier = Modifier.size(LuminaIconSize.Small),
                    )
                    Text(
                        stringResource(Res.string.ui_use_biometrics_7827a5),
                        modifier = Modifier.padding(start = ButtonDefaults.IconSpacing),
                    )
                }
            }
        }
    }
}

private fun Key.pinDigit(): String? = when (this) {
    Key.Zero, Key.NumPad0 -> "0"
    Key.One, Key.NumPad1 -> "1"
    Key.Two, Key.NumPad2 -> "2"
    Key.Three, Key.NumPad3 -> "3"
    Key.Four, Key.NumPad4 -> "4"
    Key.Five, Key.NumPad5 -> "5"
    Key.Six, Key.NumPad6 -> "6"
    Key.Seven, Key.NumPad7 -> "7"
    Key.Eight, Key.NumPad8 -> "8"
    Key.Nine, Key.NumPad9 -> "9"
    else -> null
}

@Composable
private fun PinKeypad(onDigit: (String) -> Unit, onBackspace: () -> Unit) {
    val rows =
        listOf(
            listOf("1", "2", "3"),
            listOf("4", "5", "6"),
            listOf("7", "8", "9"),
            listOf("", "0", "⌫"),
        )
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        rows.forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { key ->
                    when (key) {
                        "" -> Spacer(modifier = Modifier.size(72.dp))
                        "⌫" ->
                            IconButton(onClick = onBackspace, modifier = Modifier.size(72.dp)) {
                                Icon(
                                    com.lumina.ui.components.home.OmarchyHomeIcons.Backspace,
                                    contentDescription = stringResource(Res.string.session_backspace),
                                )
                            }
                        else ->
                            OmarchyOutlinedButton(
                                onClick = { onDigit(key) },
                                modifier = Modifier.size(72.dp),
                            ) {
                                Text(key, style = MaterialTheme.typography.titleLarge)
                            }
                    }
                }
            }
        }
    }
}
