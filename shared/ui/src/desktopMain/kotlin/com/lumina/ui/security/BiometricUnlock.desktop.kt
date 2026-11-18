package com.lumina.ui.security

import androidx.compose.runtime.Composable

@Composable
internal actual fun rememberBiometricUnlock(): (suspend (String) -> Boolean)? = null
