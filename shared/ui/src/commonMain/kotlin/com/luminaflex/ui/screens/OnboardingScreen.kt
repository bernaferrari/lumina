package com.luminaflex.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.luminaflex.ui.components.home.MobileWelcome

/** Onboarding starts the real task immediately; readiness is established by setup. */
@Composable
fun OnboardingWizard(onDismiss: () -> Unit, onConnectToComputer: () -> Unit, onShareComputer: () -> Unit, modifier: Modifier = Modifier) {
    MobileWelcome(
        onConnect = onConnectToComputer,
        onShare = onShareComputer,
        onDismiss = onDismiss,
        modifier = modifier,
    )
}
