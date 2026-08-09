package com.luminaflex.ui.security

actual fun isBiometricUnlockAvailable(): Boolean = false

actual fun requestBiometricUnlock(title: String): Boolean = false
