package com.lumina.ui.security

import androidx.activity.compose.LocalActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_confirm_identity_to_open_lumina
import com.lumina.ui.res.pio_use_pin
import kotlinx.coroutines.suspendCancellableCoroutine
import org.jetbrains.compose.resources.getString
import kotlin.coroutines.resume

@Composable
internal actual fun rememberBiometricUnlock(): (suspend (String) -> Boolean)? {
    val activity = LocalActivity.current as? FragmentActivity ?: return null
    val canAuthenticate = BiometricManager.from(activity)
        .canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)
    if (canAuthenticate != BiometricManager.BIOMETRIC_SUCCESS) return null
    return remember(activity) { { title -> requestBiometricUnlock(activity, title) } }
}

private suspend fun requestBiometricUnlock(activity: FragmentActivity, title: String): Boolean {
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
