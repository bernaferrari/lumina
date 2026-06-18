package com.luminaflex.ui.platform

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.io.File
import java.security.MessageDigest

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HostOnboardingSheet(
    visible: Boolean,
    onDismiss: () -> Unit,
    onStartSharing: () -> Unit,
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
                text = "Lumina generates a trust certificate on this Mac. " +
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
                text = "Certificate: ${defaultHostCertPath().absolutePath}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(
                onClick = {
                    onStartSharing()
                    onDismiss()
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Start sharing")
            }
        }
    }
}

fun defaultHostCertPath(): File {
    val home = System.getProperty("user.home") ?: "."
    return File(home, ".luminaflex/host-cert.der").apply { parentFile?.mkdirs() }
}

fun readHostCertFingerprint(): String? {
    val cert = defaultHostCertPath()
    if (!cert.exists()) return null
    val digest = MessageDigest.getInstance("SHA-256").digest(cert.readBytes())
    return digest.joinToString(":") { byte -> "%02X".format(byte) }
}