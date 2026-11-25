package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.lumina.domain.coroutines.suspendRunCatching
import com.lumina.domain.repository.ConfigRepository
import com.lumina.ui.config.collectConfigAsState
import com.lumina.ui.res.Res
import com.lumina.ui.res.platform_couldn_t_start_screen_sharing
import com.lumina.ui.res.platform_ios_can_share_your_screen_controlling
import com.lumina.ui.text.resolve
import com.lumina.ui.viewmodel.HomeViewModel
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject

@Composable
fun IosHostSharingOverlay() {
    val l10nCouldnTStartScreen = stringResource(Res.string.platform_couldn_t_start_screen_sharing)
    val l10nIosCanShareYour = stringResource(Res.string.platform_ios_can_share_your_screen_controlling)
    val showOnboarding by IosHostSharingUi.showOnboarding.collectAsState()
    if (!showOnboarding) return
    val configRepository: ConfigRepository = koinInject()
    val homeViewModel: HomeViewModel = koinInject()
    androidx.compose.runtime.DisposableEffect(homeViewModel) { onDispose { homeViewModel.close() } }
    val homeState by homeViewModel.container.stateFlow.collectAsState()
    val appConfig by configRepository.collectConfigAsState()
    var relayUrlDraft by remember(appConfig.connectivity.relayUrl) {
        mutableStateOf(appConfig.connectivity.relayUrl.orEmpty())
    }
    val scope = rememberCoroutineScope()

    HostOnboardingSheet(
        visible = showOnboarding,
        onDismiss = { IosHostSharingUi.closeOnboarding() },
        onPrepareSharing = {
            scope.launch { homeViewModel.ensureHostReady() }
        },
        onStartSharing = {
            suspendRunCatching {
                homeViewModel.ensureHostReady().getOrThrow()
                IosHostLauncher.startFromSettings(appConfig.streaming)
                if (!IosHostLauncher.isRunning.value) {
                    error(IosHostLauncher.lastError.value?.resolve() ?: l10nCouldnTStartScreen)
                }
            }
        },
        relayUrl = appConfig.connectivity.relayUrl,
        relayDeviceId = appConfig.connectivity.relayDeviceId,
        relayDevicePassword = appConfig.connectivity.relayDevicePassword,
        isRegisteringRelay = homeState.isRegisteringRelayDevice,
        remoteControlHint = l10nIosCanShareYour,
    )
}
