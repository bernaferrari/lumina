package com.lumina.ui.security

import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_confirm_identity_to_open_lumina
import com.lumina.ui.res.pio_use_pin
import kotlinx.coroutines.suspendCancellableCoroutine
import org.jetbrains.compose.resources.getString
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
    val subtitle = getString(Res.string.pio_confirm_identity_to_open_lumina)
    val usePin = getString(Res.string.pio_use_pin)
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
                .setSubtitle(subtitle)
                .setNegativeButtonText(usePin)
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                .build(),
        )
    }
}
