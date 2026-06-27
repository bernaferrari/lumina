package com.luminaflex.ui.security

import platform.LocalAuthentication.LAContext
import platform.LocalAuthentication.LAPolicyDeviceOwnerAuthenticationWithBiometrics
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait
import platform.darwin.dispatch_time
import platform.darwin.DISPATCH_TIME_NOW
import kotlin.native.concurrent.AtomicInt

/**
 * iOS actual — uses LocalAuthentication (LAContext) for Touch ID / Face ID.
 * The evaluatePolicy callback fires on the main thread; we block the caller
 * (which runs on a background coroutine) via a GCD semaphore.
 */
actual fun isBiometricUnlockAvailable(): Boolean {
    val context = LAContext()
    return context.canEvaluatePolicy(
        LAPolicyDeviceOwnerAuthenticationWithBiometrics,
        error = null,
    )
}

actual fun requestBiometricUnlock(title: String): Boolean {
    val context = LAContext()
    val success = AtomicInt(0) // 0 = pending, 1 = succeeded
    val semaphore = dispatch_semaphore_create(0)

    context.evaluatePolicy(
        LAPolicyDeviceOwnerAuthenticationWithBiometrics,
        localizedReason = title,
    ) { ok, _ ->
        if (ok) success.value = 1
        dispatch_semaphore_signal(semaphore)
    }

    // Wait up to 30 seconds (in nanoseconds: 30 * 1_000_000_000).
    dispatch_semaphore_wait(semaphore, dispatch_time(DISPATCH_TIME_NOW, 30_000_000_000))
    return success.value == 1
}
