package com.luminaflex.ui.security

import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.suspendCancellableCoroutine
import java.lang.ref.WeakReference
import kotlin.coroutines.resume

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

actual suspend fun requestBiometricUnlock(title: String): Boolean {
    val activity = activityRef?.get() ?: return false
    return suspendCancellableCoroutine { continuation ->
        val prompt =
            BiometricPrompt(
                activity,
                ContextCompat.getMainExecutor(activity),
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        if (continuation.isActive) continuation.resume(true)
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        if (continuation.isActive) continuation.resume(false)
                    }

                    // A failed scan keeps the system prompt open so the user can retry.
                    override fun onAuthenticationFailed() = Unit
                },
            )
        continuation.invokeOnCancellation { prompt.cancelAuthentication() }
        prompt.authenticate(
            BiometricPrompt.PromptInfo
                .Builder()
                .setTitle(title)
                .setSubtitle("Confirm your identity to open LuminaFlex")
                .setNegativeButtonText("Use PIN")
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                .build(),
        )
    }
}
