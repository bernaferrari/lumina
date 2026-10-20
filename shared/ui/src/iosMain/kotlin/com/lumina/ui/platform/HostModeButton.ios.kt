package com.lumina.ui.platform

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ScreenShare
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.StreamQualityProfiles
import com.lumina.domain.repository.ConfigRepository
import com.lumina.ui.config.collectConfigAsState
import com.lumina.ui.res.*
import com.lumina.ui.text.asString
import com.lumina.ui.viewmodel.qualityProfileDetail
import com.lumina.ui.viewmodel.qualityProfileLabel
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject

@Composable
actual fun HostModeButton(modifier: Modifier) {
    val configRepository: ConfigRepository = koinInject()
    val appConfig by configRepository.collectConfigAsState()
    val streaming = appConfig.streaming
    val profile = StreamQualityProfiles.resolve(streaming)
    val running by IosHostLauncher.isRunning.collectAsState()
    val hostError by IosHostLauncher.lastError.collectAsState()

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = stringResource(Res.string.pio_ios_tap_below_allow_screen_recording),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = stringResource(
                Res.string.pio_quality_label_detail,
                qualityProfileLabel(profile).asString(),
                qualityProfileDetail(profile).asString(),
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (running) {
            EmbeddedHostInvitationButton(viewOnly = true)
            FilledTonalButton(
                onClick = { IosHostLauncher.stop() },
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
            ) {
                Icon(Icons.Rounded.Stop, contentDescription = stringResource(Res.string.host_stop_sharing))
                Text(stringResource(Res.string.host_stop_sharing), modifier = Modifier.padding(start = 8.dp))
            }
        } else {
            Button(
                onClick = { IosHostSharingUi.openOnboarding() },
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
            ) {
                Icon(Icons.AutoMirrored.Rounded.ScreenShare, contentDescription = stringResource(Res.string.host_start_sharing))
                Text(stringResource(Res.string.host_start_sharing), modifier = Modifier.padding(start = 8.dp))
            }
        }
        Text(
            text = stringResource(hostOnboardingFooterHint()),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        hostError?.let { message ->
            Text(
                text = message.asString(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}
