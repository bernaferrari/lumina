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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

@Composable
fun DesktopHostSharingOverlay() {
    val configRepository: ConfigRepository = koinInject()
    val homeViewModel: HomeViewModel = koinInject()
    val homeState by homeViewModel.container.stateFlow.collectAsState()
    val appConfig by configRepository.observeConfig().collectAsState(initial = LuminaConfig())
    var relayUrlDraft by remember(appConfig.connectivity.relayUrl) {
        mutableStateOf(appConfig.connectivity.relayUrl.orEmpty())
    }
    val showOnboarding by DesktopHostSharingUi.showOnboarding.collectAsState()
    val scope = rememberCoroutineScope()

    HostOnboardingSheet(
        visible = showOnboarding,
        onDismiss = { DesktopHostSharingUi.closeOnboarding() },
        onPrepareSharing = {
            scope.launch { homeViewModel.ensureHostReady() }
        },
        onStartSharing = {
            runCatching {
                homeViewModel.ensureHostReady().getOrThrow()
                withContext(Dispatchers.IO) {
                    DesktopHostLauncher.startFromSettings(appConfig.streaming)
                }
            }
        },
        relayUrl = appConfig.connectivity.relayUrl,
        relayDeviceId = appConfig.connectivity.relayDeviceId,
        relayDevicePassword = appConfig.connectivity.relayDevicePassword,
        isRegisteringRelay = homeState.isRegisteringRelayDevice,
        relayUrlDraft = relayUrlDraft,
        onRelayUrlDraftChange = { relayUrlDraft = it },
        onApplyRelayUrl = { url -> homeViewModel.configureRelayForHost(url) },
    )
}
