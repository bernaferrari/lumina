@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.lumina.ui.security

import androidx.compose.runtime.Composable
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.LocalAuthentication.LAContext
import platform.LocalAuthentication.LAPolicyDeviceOwnerAuthenticationWithBiometrics
import kotlin.coroutines.resume

@Composable
internal actual fun rememberBiometricUnlock(): (suspend (String) -> Boolean)? = if (LAContext().canEvaluatePolicy(
        LAPolicyDeviceOwnerAuthenticationWithBiometrics,
        error = null,
    )
) {
    ::requestBiometricUnlock
} else {
    null
}

private suspend fun requestBiometricUnlock(title: String): Boolean {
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
