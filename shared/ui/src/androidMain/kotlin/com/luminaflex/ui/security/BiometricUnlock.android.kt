package com.luminaflex.ui.security

import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private var activityRef: WeakReference<FragmentActivity>? = null

fun bindBiometricActivity(activity: FragmentActivity) {
    activityRef = WeakReference(activity)
}

actual fun isBiometricUnlockAvailable(): Boolean {
    val activity = activityRef?.get() ?: return false
    val manager = BiometricManager.from(activity)
    return manager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) ==
        BiometricManager.BIOMETRIC_SUCCESS
}

actual fun requestBiometricUnlock(title: String): Boolean {
    val activity = activityRef?.get() ?: return false
    val success = AtomicBoolean(false)
    val latch = CountDownLatch(1)
    val executor = ContextCompat.getMainExecutor(activity)
    val prompt =
        BiometricPrompt(
            activity,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    success.set(true)
                    latch.countDown()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    latch.countDown()
                }

                override fun onAuthenticationFailed() = Unit
            },
        )
    prompt.authenticate(
        BiometricPrompt.PromptInfo
            .Builder()
            .setTitle(title)
            .setSubtitle("Confirm your identity to open LuminaFlex")
            .setNegativeButtonText("Use PIN")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .build(),
    )
    latch.await(30, TimeUnit.SECONDS)
    return success.get()
}
