package com.lumina.ui.security

import androidx.compose.runtime.Composable

/** Platform biometric prompt. Implementations must never block the UI thread. */
@Composable
internal expect fun rememberBiometricUnlock(): (suspend (String) -> Boolean)?
