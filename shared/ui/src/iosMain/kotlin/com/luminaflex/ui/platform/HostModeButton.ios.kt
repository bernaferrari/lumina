package com.luminaflex.ui.platform

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ScreenShare
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.LuminaConfig
import com.luminaflex.domain.model.StreamQualityProfiles
import com.luminaflex.domain.repository.ConfigRepository
import com.luminaflex.ui.viewmodel.HomeViewModel
import org.koin.compose.koinInject

@Composable
actual fun HostModeButton(modifier: Modifier) {
    val configRepository: ConfigRepository = koinInject()
    val homeViewModel: HomeViewModel = koinInject()
    val homeState by homeViewModel.container.stateFlow.collectAsState()
    val appConfig by configRepository.observeConfig().collectAsState(initial = LuminaConfig())
    val streaming = appConfig.streaming
    val profile = StreamQualityProfiles.resolve(streaming)
    val running by IosHostLauncher.isRunning.collectAsState()
    val hostError by IosHostLauncher.lastError.collectAsState()
    var showOnboarding by remember { mutableStateOf(false) }

    HostOnboardingSheet(
        visible = showOnboarding,
        onDismiss = { showOnboarding = false },
        onStartSharing = { IosHostLauncher.startFromSettings(streaming) },
        relayUrl = appConfig.connectivity.relayUrl,
        relayDeviceId = appConfig.connectivity.relayDeviceId,
        relayDevicePassword = appConfig.connectivity.relayDevicePassword,
        isRegisteringRelay = homeState.isRegisteringRelayDevice,
        onCopied = { message -> homeViewModel.showCopiedMessage(message) },
        remoteControlHint = "iOS can share your screen. Controlling this iPhone from another device is limited by platform policy.",
    )

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = "Tap below and allow screen recording when iOS asks.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = "Quality: ${profile.label} (${profile.detailLine})",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (running) {
            FilledTonalButton(
                onClick = { IosHostLauncher.stop() },
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
            ) {
                Icon(Icons.Rounded.Stop, contentDescription = "Stop sharing")
                Text("Stop sharing", modifier = Modifier.padding(start = 8.dp))
            }
        } else {
            Button(
                onClick = { showOnboarding = true },
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
            ) {
                Icon(Icons.Rounded.ScreenShare, contentDescription = "Start sharing this screen")
                Text("Start sharing", modifier = Modifier.padding(start = 8.dp))
            }
        }
        Text(
            text = hostOnboardingFooterHint(),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        hostError?.let { message ->
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}