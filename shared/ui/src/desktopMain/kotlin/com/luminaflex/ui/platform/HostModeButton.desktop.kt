package com.luminaflex.ui.platform

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.automirrored.rounded.ScreenShare
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.luminaflex.ui.viewmodel.HomeViewModel
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.StreamQualityProfiles
import com.luminaflex.domain.repository.ConfigRepository
import org.koin.compose.koinInject
import com.luminaflex.ui.res.*
import org.jetbrains.compose.resources.stringResource

@Composable
actual fun HostModeButton(modifier: Modifier) {
    val configRepository: ConfigRepository = koinInject()
    val appConfig by configRepository.observeConfig().collectAsState(
        initial = com.luminaflex.domain.model.LuminaConfig(),
    )
    val streaming = appConfig.streaming
    val profile = StreamQualityProfiles.resolve(streaming)
    val running by DesktopHostLauncher.isRunning.collectAsState()

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = "Quality: ${profile.label} (${profile.detailLine})",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (running) {
            FilledTonalButton(
                onClick = { DesktopHostLauncher.stop() },
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
            ) {
                Icon(Icons.Rounded.Stop, contentDescription = stringResource(Res.string.host_stop_sharing))
                Text(stringResource(Res.string.host_stop_sharing), modifier = Modifier.padding(start = 8.dp))
            }
        } else {
            Button(
                onClick = { DesktopHostSharingUi.openOnboarding() },
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
            ) {
                Icon(Icons.AutoMirrored.Rounded.ScreenShare, contentDescription = stringResource(Res.string.host_start_sharing))
                Text(stringResource(Res.string.host_start_sharing), modifier = Modifier.padding(start = 8.dp))
            }
        }
        Text(
            text = hostOnboardingFooterHint(),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}