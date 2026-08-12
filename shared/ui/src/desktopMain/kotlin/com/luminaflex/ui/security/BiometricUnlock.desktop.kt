package com.luminaflex.ui.security

actual fun isBiometricUnlockAvailable(): Boolean = false

actual suspend fun requestBiometricUnlock(title: String): Boolean = false
