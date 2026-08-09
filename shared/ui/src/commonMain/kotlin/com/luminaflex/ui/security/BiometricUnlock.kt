package com.luminaflex.ui.security

/** Platform biometric prompt — Android uses BiometricPrompt; desktop/iOS return false. */
expect fun isBiometricUnlockAvailable(): Boolean

expect fun requestBiometricUnlock(title: String): Boolean
