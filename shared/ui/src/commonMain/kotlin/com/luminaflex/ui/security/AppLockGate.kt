package com.luminaflex.ui.security

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.luminaflex.domain.model.LuminaConfig
import com.luminaflex.domain.security.PinHasher

@Composable
fun AppLockGate(config: LuminaConfig, content: @Composable () -> Unit) {
    var unlocked by rememberSaveable { mutableStateOf(false) }
    val pinHash = config.security.pinHash
    val lockRequired = config.security.requirePin && !pinHash.isNullOrBlank()

    ObserveAppBackground(onBackground = {
        if (lockRequired) unlocked = false
    })

    if (!lockRequired || unlocked) {
        content()
        return
    }

    AppLockScreen(
        biometricAvailable = isBiometricUnlockAvailable(),
        biometricEnabled = config.security.biometricUnlock,
        onUnlock = { pin -> PinHasher.verify(pin, pinHash) },
        onBiometricUnlock =
        if (config.security.biometricUnlock) {
            suspend { requestBiometricUnlock("Unlock LuminaFlex") }
        } else {
            null
        },
        onUnlocked = { unlocked = true },
    )
}
