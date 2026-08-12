@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.luminaflex.ui.security

import kotlinx.coroutines.suspendCancellableCoroutine
import platform.LocalAuthentication.LAContext
import platform.LocalAuthentication.LAPolicyDeviceOwnerAuthenticationWithBiometrics
import kotlin.coroutines.resume

/** iOS actual — bridges LocalAuthentication into a cancellable coroutine. */
actual fun isBiometricUnlockAvailable(): Boolean {
    val context = LAContext()
    return context.canEvaluatePolicy(
        LAPolicyDeviceOwnerAuthenticationWithBiometrics,
        error = null,
    )
}

actual suspend fun requestBiometricUnlock(title: String): Boolean {
    val context = LAContext()
    return suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { context.invalidate() }
        context.evaluatePolicy(
            LAPolicyDeviceOwnerAuthenticationWithBiometrics,
            localizedReason = title,
        ) { succeeded, _ ->
            if (continuation.isActive) continuation.resume(succeeded)
        }
    }
}
