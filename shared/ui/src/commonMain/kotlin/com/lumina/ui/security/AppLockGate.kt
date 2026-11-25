package com.lumina.ui.security

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.security.PinHasher
import com.lumina.ui.res.Res
import com.lumina.ui.res.app_unlock_lumina
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject

internal val LocalAppPrivacyLocked = staticCompositionLocalOf { false }
internal val LocalAppPrivacyLockEnabled = staticCompositionLocalOf { false }

@Composable
fun AppLockGate(config: LuminaConfig, session: AppLockSession = koinInject(), content: @Composable () -> Unit) {
    val l10nUnlockLumina = stringResource(Res.string.app_unlock_lumina)
    val pinHash = config.security.pinHash
    val lockRequired = config.security.requirePin && !pinHash.isNullOrBlank()
    ProtectAppTaskPreview(lockRequired)

    ObserveAppBackground(onBackground = {
        if (lockRequired) session.lock()
    })

    val locked = lockRequired && !session.isUnlocked(pinHash)
    var previouslyOpen by remember { mutableStateOf(false) }
    if (!locked) SideEffect { previouslyOpen = true }

    Layout(
        modifier = Modifier.fillMaxSize(),
        content = {
            if (previouslyOpen || !locked) {
                val hidden = if (locked) {
                    Modifier.clearAndSetSemantics { hideFromAccessibility() }
                        .onPreviewKeyEvent { true }
                } else {
                    Modifier
                }
                Box(Modifier.fillMaxSize().then(hidden)) {
                    CompositionLocalProvider(
                        LocalAppPrivacyLocked provides locked,
                        LocalAppPrivacyLockEnabled provides lockRequired,
                        content = content,
                    )
                }
            }
            if (locked) {
                Box(Modifier.fillMaxSize()) {
                    val biometricUnlock = rememberBiometricUnlock()
                    AppLockScreen(
                        biometricAvailable = biometricUnlock != null,
                        biometricEnabled = config.security.biometricUnlock,
                        onUnlock = { pin -> PinHasher.verify(pin, pinHash) },
                        onBiometricUnlock = if (config.security.biometricUnlock && biometricUnlock != null) {
                            suspend { biometricUnlock(l10nUnlockLumina) }
                        } else {
                            null
                        },
                        onUnlocked = { session.unlock(pinHash) },
                    )
                }
            }
        },
    ) { children, constraints ->
        // Keep the navigation and session owners composed. Only the lock screen
        // is measured and placed, so remote pixels and hit targets are absent.
        val visible = children.last().measure(constraints)
        layout(visible.width, visible.height) { visible.placeRelative(0, 0) }
    }
}
