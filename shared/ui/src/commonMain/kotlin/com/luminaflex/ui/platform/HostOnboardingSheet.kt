package com.luminaflex.ui.platform

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.luminaflex.engine.platform.resolveHostCertPath
import com.luminaflex.ui.components.LuminaLoadingIndicator

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun HostOnboardingSheet(
    visible: Boolean,
    onDismiss: () -> Unit,
    onStartSharing: () -> Unit,
    relayUrl: String? = null,
    relayDeviceId: String? = null,
    relayDevicePassword: String? = null,
    isRegisteringRelay: Boolean = false,
    onCopied: (String) -> Unit = {},
    remoteControlHint: String? = null,
    onOpenRemoteControlSettings: (() -> Unit)? = null,
) {
    if (!visible) return
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var fingerprint by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(visible) {
        fingerprint = readHostCertFingerprint()
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Share this screen",
                style = MaterialTheme.typography.headlineSmall,
            )
            Text(
                text = "Lumina generates a trust certificate on ${hostOnboardingDeviceLabel()}. " +
                    "Viewers verify the fingerprint on first connect.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            fingerprint?.let { fp ->
                Text(
                    text = "Certificate fingerprint\n$fp",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Text(
                text = "Certificate: ${resolveHostCertPath("host-cert.der")}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (!relayUrl.isNullOrBlank()) {
                Text(
                    text = "Connect from anywhere",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = "Share this 9-digit ID and password so others can reach you through the relay.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                when {
                    isRegisteringRelay -> {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            LuminaLoadingIndicator(size = 24.dp)
                            Text(
                                text = "Registering with relay…",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                    !relayDeviceId.isNullOrBlank() -> {
                        Text(
                            text = relayDeviceId,
                            style = MaterialTheme.typography.headlineSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        if (!relayDevicePassword.isNullOrBlank()) {
                            Text(
                                text = "Password: $relayDevicePassword",
                                style = MaterialTheme.typography.bodyMedium,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(
                                onClick = {
                                    writeClipboardText(relayDeviceId)
                                    onCopied("Device ID copied")
                                },
                            ) {
                                Text("Copy ID")
                            }
                            if (!relayDevicePassword.isNullOrBlank()) {
                                FilledTonalButton(
                                    onClick = {
                                        writeClipboardText(relayDevicePassword)
                                        onCopied("Password copied")
                                    },
                                ) {
                                    Text("Copy password")
                                }
                            }
                        }
                    }
                    else -> {
                        Text(
                            text = "Relay registration will complete when you start sharing.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            if (!remoteControlHint.isNullOrBlank()) {
                Text(
                    text = "Remote control",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = remoteControlHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (onOpenRemoteControlSettings != null) {
                    FilledTonalButton(
                        onClick = onOpenRemoteControlSettings,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Open Accessibility settings")
                    }
                }
            }

            Button(
                onClick = {
                    onStartSharing()
                    onDismiss()
                },
                enabled = !isRegisteringRelay,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Start sharing")
            }
        }
    }
}