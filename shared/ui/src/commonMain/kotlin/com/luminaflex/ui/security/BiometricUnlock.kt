package com.luminaflex.ui.security

/** Platform biometric prompt. Implementations must never block the UI thread. */
expect fun isBiometricUnlockAvailable(): Boolean

expect suspend fun requestBiometricUnlock(title: String): Boolean
