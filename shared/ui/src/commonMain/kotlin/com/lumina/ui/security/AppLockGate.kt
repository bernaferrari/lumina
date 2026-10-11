package com.lumina.ui.security

import androidx.compose.runtime.Composable
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.security.PinHasher
import org.koin.compose.koinInject

@Composable
fun AppLockGate(config: LuminaConfig, session: AppLockSession = koinInject(), content: @Composable () -> Unit) {
    val pinHash = config.security.pinHash
    val lockRequired = config.security.requirePin && !pinHash.isNullOrBlank()

    ObserveAppBackground(onBackground = {
        if (lockRequired) session.lock()
    })

    if (!lockRequired || session.isUnlocked(pinHash)) {
        content()
        return
    }

    AppLockScreen(
        biometricAvailable = isBiometricUnlockAvailable(),
        biometricEnabled = config.security.biometricUnlock,
        onUnlock = { pin -> PinHasher.verify(pin, pinHash) },
        onBiometricUnlock =
        if (config.security.biometricUnlock) {
            suspend { requestBiometricUnlock("Unlock Lumina") }
        } else {
            null
        },
        onUnlocked = { session.unlock(pinHash) },
    )
}
