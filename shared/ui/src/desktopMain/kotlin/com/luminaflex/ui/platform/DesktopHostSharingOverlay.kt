package com.luminaflex.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import com.luminaflex.domain.model.LuminaConfig
import com.luminaflex.domain.repository.ConfigRepository
import com.luminaflex.ui.viewmodel.HomeViewModel
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

@Composable
fun DesktopHostSharingOverlay() {
    val configRepository: ConfigRepository = koinInject()
    val homeViewModel: HomeViewModel = koinInject()
    val homeState by homeViewModel.container.stateFlow.collectAsState()
    val appConfig by configRepository.observeConfig().collectAsState(initial = LuminaConfig())
    val showOnboarding by DesktopHostSharingUi.showOnboarding.collectAsState()
    val scope = rememberCoroutineScope()

    HostOnboardingSheet(
        visible = showOnboarding,
        onDismiss = { DesktopHostSharingUi.closeOnboarding() },
        onStartSharing = {
            scope.launch {
                homeViewModel.ensureHostReady()
                DesktopHostLauncher.startFromSettings(appConfig.streaming)
                DesktopHostSharingUi.closeOnboarding()
            }
        },
        relayUrl = appConfig.connectivity.relayUrl,
        relayDeviceId = appConfig.connectivity.relayDeviceId,
        relayDevicePassword = appConfig.connectivity.relayDevicePassword,
        isRegisteringRelay = homeState.isRegisteringRelayDevice,
        onCopied = { message -> homeViewModel.showCopiedMessage(message) },
    )
}