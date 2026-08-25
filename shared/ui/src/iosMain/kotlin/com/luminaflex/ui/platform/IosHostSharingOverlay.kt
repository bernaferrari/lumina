package com.luminaflex.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.luminaflex.domain.model.LuminaConfig
import com.luminaflex.domain.repository.ConfigRepository
import com.luminaflex.ui.viewmodel.HomeViewModel
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

@Composable
fun IosHostSharingOverlay() {
    val configRepository: ConfigRepository = koinInject()
    val homeViewModel: HomeViewModel = koinInject()
    val homeState by homeViewModel.container.stateFlow.collectAsState()
    val appConfig by configRepository.observeConfig().collectAsState(initial = LuminaConfig())
    var relayUrlDraft by remember(appConfig.connectivity.relayUrl) {
        mutableStateOf(appConfig.connectivity.relayUrl.orEmpty())
    }
    val showOnboarding by IosHostSharingUi.showOnboarding.collectAsState()
    val scope = rememberCoroutineScope()

    HostOnboardingSheet(
        visible = showOnboarding,
        onDismiss = { IosHostSharingUi.closeOnboarding() },
        onPrepareSharing = {
            scope.launch { homeViewModel.ensureHostReady() }
        },
        onStartSharing = {
            runCatching {
                homeViewModel.ensureHostReady().getOrThrow()
                IosHostLauncher.startFromSettings(
                    appConfig.streaming,
                    e2eeCredential =
                    appConfig.viewer.relayConnectPassword?.takeIf { it.isNotBlank() }
                        ?: appConfig.connectivity.relayDevicePassword?.takeIf { it.isNotBlank() },
                )
                check(IosHostLauncher.isRunning.value) {
                    IosHostLauncher.lastError.value ?: "Couldn't start screen sharing"
                }
            }
        },
        relayUrl = appConfig.connectivity.relayUrl,
        relayDeviceId = appConfig.connectivity.relayDeviceId,
        relayDevicePassword = appConfig.connectivity.relayDevicePassword,
        isRegisteringRelay = homeState.isRegisteringRelayDevice,
        remoteControlHint = "iOS can share your screen. Controlling this iPhone from another device is limited by platform policy.",
    )
}
