package com.luminaflex.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.OutlinedButton
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.FrameRateOption
import com.luminaflex.domain.model.HostPowerAction
import com.luminaflex.domain.model.StreamQualityPreset
import com.luminaflex.eventlog.InteractionLogger
import com.luminaflex.ui.platform.HostModeButton
import com.luminaflex.ui.platform.TrackInteractionSurface
import com.luminaflex.ui.platform.desktopHostEntryHint
import com.luminaflex.ui.platform.hideDockWhenBackgroundedDescription
import com.luminaflex.ui.platform.homeShareLinkLabel
import com.luminaflex.ui.platform.menuBarIconSettingDescription
import com.luminaflex.ui.platform.menuBarIconSettingTitle
import com.luminaflex.ui.platform.prefersHostInTray
import com.luminaflex.ui.platform.supportsHideDockWhenBackgrounded
import com.luminaflex.ui.platform.supportsMenuBarIconSetting
import com.luminaflex.ui.platform.prefersSettingsDialog
import com.luminaflex.ui.platform.showHostProminentOnHome
import com.luminaflex.ui.platform.supportsHostMode
import com.luminaflex.ui.platform.supportsMdnsDiscovery
import com.luminaflex.ui.platform.supportsPhoneViewportSetting
import com.luminaflex.ui.viewmodel.HomeSettingsState
import org.koin.compose.koinInject

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SettingsSheet(
    visible: Boolean,
    settings: HomeSettingsState,
    showHostNotificationToggle: Boolean,
    onDismiss: () -> Unit,
    onAutoFindDevicesChanged: (Boolean) -> Unit,
    onAutoConnectChanged: (Boolean) -> Unit,
    onTailscaleChanged: (Boolean) -> Unit,
    onPhoneViewportChanged: (Boolean) -> Unit,
    onHostNotificationChanged: (Boolean) -> Unit,
    onThemeChanged: (String) -> Unit,
    onStreamQualityChanged: (StreamQualityPreset) -> Unit,
    onHighQualityColorChanged: (Boolean) -> Unit,
    onSmoothScalingChanged: (Boolean) -> Unit,
    onFrameRateLockChanged: (Boolean) -> Unit,
    onTargetFpsChanged: (Int) -> Unit,
    onRequirePinChanged: (Boolean) -> Unit,
    onSetPinRequested: () -> Unit,
    onBiometricUnlockChanged: (Boolean) -> Unit,
    onAuditLoggingChanged: (Boolean) -> Unit,
    onDeveloperModeChanged: (Boolean) -> Unit,
    onMenuBarIconChanged: (Boolean) -> Unit,
    onHideDockWhenBackgroundedChanged: (Boolean) -> Unit,
    onTurnUrlChanged: (String) -> Unit,
    onTurnUsernameChanged: (String) -> Unit,
    onTurnCredentialChanged: (String) -> Unit,
    onCollaborationChanged: (Boolean) -> Unit,
    onAiAssistChanged: (Boolean) -> Unit,
    onPrintingChanged: (Boolean) -> Unit,
    onHotCornersChanged: (Boolean) -> Unit,
    onOnDisconnectActionChanged: (HostPowerAction) -> Unit,
    onTrustLastConnectedHost: () -> Unit,
    onRemoveTrustedHost: (String) -> Unit,
    onRelayUrlChanged: (String) -> Unit = {},
    onAutoReconnectSessionsChanged: (Boolean) -> Unit = {},
    onTransportPreferenceChanged: (com.luminaflex.domain.model.TransportPreference) -> Unit = {},
    onExportConfigYaml: () -> Unit = {},
) {

    TrackInteractionSurface(surface = "sheet.settings")

    if (prefersSettingsDialog) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Settings") },
            text = {
                SettingsBody(
                    settings = settings,
                    showHostNotificationToggle = showHostNotificationToggle,
                    onAutoFindDevicesChanged = onAutoFindDevicesChanged,
                    onAutoConnectChanged = onAutoConnectChanged,
                    onTailscaleChanged = onTailscaleChanged,
                    onPhoneViewportChanged = onPhoneViewportChanged,
                    onHostNotificationChanged = onHostNotificationChanged,
                    onThemeChanged = onThemeChanged,
                    onStreamQualityChanged = onStreamQualityChanged,
                    onHighQualityColorChanged = onHighQualityColorChanged,
                    onSmoothScalingChanged = onSmoothScalingChanged,
                    onFrameRateLockChanged = onFrameRateLockChanged,
                    onTargetFpsChanged = onTargetFpsChanged,
                    onRequirePinChanged = onRequirePinChanged,
                    onSetPinRequested = onSetPinRequested,
                    onBiometricUnlockChanged = onBiometricUnlockChanged,
                    onAuditLoggingChanged = onAuditLoggingChanged,
                    onDeveloperModeChanged = onDeveloperModeChanged,
                    onMenuBarIconChanged = onMenuBarIconChanged,
                    onHideDockWhenBackgroundedChanged = onHideDockWhenBackgroundedChanged,
                    onTurnUrlChanged = onTurnUrlChanged,
                    onTurnUsernameChanged = onTurnUsernameChanged,
                    onTurnCredentialChanged = onTurnCredentialChanged,
                    onCollaborationChanged = onCollaborationChanged,
                    onAiAssistChanged = onAiAssistChanged,
                    onPrintingChanged = onPrintingChanged,
                    onHotCornersChanged = onHotCornersChanged,
                    onOnDisconnectActionChanged = onOnDisconnectActionChanged,
                    onTrustLastConnectedHost = onTrustLastConnectedHost,
                    onRemoveTrustedHost = onRemoveTrustedHost,
                    onRelayUrlChanged = onRelayUrlChanged,
                    onAutoReconnectSessionsChanged = onAutoReconnectSessionsChanged,
                    onTransportPreferenceChanged = onTransportPreferenceChanged,
                    onExportConfigYaml = onExportConfigYaml,
                    modifier = Modifier
                        .widthIn(max = 480.dp)
                        .heightIn(max = 560.dp),
                )
            },
            confirmButton = {
                TextButton(onClick = onDismiss) {
                    Text("Done")
                }
            },
        )
    } else {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            SettingsBody(
                settings = settings,
                showHostNotificationToggle = showHostNotificationToggle,
                onAutoFindDevicesChanged = onAutoFindDevicesChanged,
                onAutoConnectChanged = onAutoConnectChanged,
                onTailscaleChanged = onTailscaleChanged,
                onPhoneViewportChanged = onPhoneViewportChanged,
                onHostNotificationChanged = onHostNotificationChanged,
                onThemeChanged = onThemeChanged,
                onStreamQualityChanged = onStreamQualityChanged,
                onHighQualityColorChanged = onHighQualityColorChanged,
                onSmoothScalingChanged = onSmoothScalingChanged,
                onFrameRateLockChanged = onFrameRateLockChanged,
                onTargetFpsChanged = onTargetFpsChanged,
                onRequirePinChanged = onRequirePinChanged,
                onSetPinRequested = onSetPinRequested,
                onBiometricUnlockChanged = onBiometricUnlockChanged,
                onAuditLoggingChanged = onAuditLoggingChanged,
                onDeveloperModeChanged = onDeveloperModeChanged,
                onMenuBarIconChanged = onMenuBarIconChanged,
                onHideDockWhenBackgroundedChanged = onHideDockWhenBackgroundedChanged,
                onTurnUrlChanged = onTurnUrlChanged,
                onTurnUsernameChanged = onTurnUsernameChanged,
                onTurnCredentialChanged = onTurnCredentialChanged,
                onCollaborationChanged = onCollaborationChanged,
                onAiAssistChanged = onAiAssistChanged,
                onPrintingChanged = onPrintingChanged,
                onHotCornersChanged = onHotCornersChanged,
                onOnDisconnectActionChanged = onOnDisconnectActionChanged,
                onTrustLastConnectedHost = onTrustLastConnectedHost,
                onRemoveTrustedHost = onRemoveTrustedHost,
                onRelayUrlChanged = onRelayUrlChanged,
                onAutoReconnectSessionsChanged = onAutoReconnectSessionsChanged,
                onTransportPreferenceChanged = onTransportPreferenceChanged,
                onExportConfigYaml = onExportConfigYaml,
            )
        }
    }
}

@Composable
private fun SettingsBody(
    settings: HomeSettingsState,
    showHostNotificationToggle: Boolean,
    onAutoFindDevicesChanged: (Boolean) -> Unit,
    onAutoConnectChanged: (Boolean) -> Unit,
    onTailscaleChanged: (Boolean) -> Unit,
    onPhoneViewportChanged: (Boolean) -> Unit,
    onHostNotificationChanged: (Boolean) -> Unit,
    onThemeChanged: (String) -> Unit,
    onStreamQualityChanged: (StreamQualityPreset) -> Unit,
    onHighQualityColorChanged: (Boolean) -> Unit,
    onSmoothScalingChanged: (Boolean) -> Unit,
    onFrameRateLockChanged: (Boolean) -> Unit,
    onTargetFpsChanged: (Int) -> Unit,
    onRequirePinChanged: (Boolean) -> Unit,
    onSetPinRequested: () -> Unit,
    onBiometricUnlockChanged: (Boolean) -> Unit,
    onAuditLoggingChanged: (Boolean) -> Unit,
    onDeveloperModeChanged: (Boolean) -> Unit,
    onMenuBarIconChanged: (Boolean) -> Unit,
    onHideDockWhenBackgroundedChanged: (Boolean) -> Unit,
    onTurnUrlChanged: (String) -> Unit,
    onTurnUsernameChanged: (String) -> Unit,
    onTurnCredentialChanged: (String) -> Unit,
    onCollaborationChanged: (Boolean) -> Unit,
    onAiAssistChanged: (Boolean) -> Unit,
    onPrintingChanged: (Boolean) -> Unit,
    onHotCornersChanged: (Boolean) -> Unit,
    onOnDisconnectActionChanged: (HostPowerAction) -> Unit,
    onTrustLastConnectedHost: () -> Unit,
    onRemoveTrustedHost: (String) -> Unit,
    onRelayUrlChanged: (String) -> Unit = {},
    onAutoReconnectSessionsChanged: (Boolean) -> Unit = {},
    onTransportPreferenceChanged: (com.luminaflex.domain.model.TransportPreference) -> Unit = {},
    onExportConfigYaml: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (!prefersSettingsDialog) {
            Text(
                text = "Settings",
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        Text(
            text = "Only change these if you want to — defaults work for most people.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(16.dp))

        SettingsToggle(
            title = "Find devices automatically",
            description = if (supportsMdnsDiscovery) {
                "Looks for computers on your Wi‑Fi when you open the app."
            } else {
                "Coming soon on this device — enter an address or use a saved computer for now."
            },
            checked = settings.autoFindDevices,
            enabled = supportsMdnsDiscovery,
            onCheckedChange = onAutoFindDevicesChanged,
        )
        SettingsToggle(
            title = "Open last computer automatically",
            description = autoConnectDescription(settings),
            checked = settings.autoConnectEnabled,
            enabled = settings.lastConnectedHostName != null,
            onCheckedChange = onAutoConnectChanged,
        )
        SettingsToggle(
            title = "Use Tailscale",
            description = "Connect through your private tailnet when you're away from home.",
            checked = settings.tailscaleEnabled,
            onCheckedChange = onTailscaleChanged,
        )
        if (supportsPhoneViewportSetting) {
            SettingsToggle(
                title = "Phone-sized viewer window",
                description = "Shrinks the window to feel like a phone screen — great for testing apps.",
                checked = settings.phoneViewportDefault,
                onCheckedChange = onPhoneViewportChanged,
            )
        }
        if (showHostNotificationToggle) {
            SettingsToggle(
                title = "Notification while sharing",
                description = "Shows a small notice on this device while others can see your screen.",
                checked = settings.hostLiveNotification,
                onCheckedChange = onHostNotificationChanged,
            )
        }

        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "Picture quality",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = settings.streamQualitySummary,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        StreamQualityPicker(
            selected = settings.streamQualityPreset,
            onSelected = onStreamQualityChanged,
        )
        SettingsToggle(
            title = "High quality color",
            description = if (supportsPhoneViewportSetting) {
                "Full color depth and wide P3 when supported. Uses more bandwidth."
            } else {
                "Full color depth and wide P3 on supported displays. Uses more bandwidth."
            },
            checked = settings.highQualityColor,
            onCheckedChange = onHighQualityColorChanged,
        )
        SettingsToggle(
            title = "Lock frame rate",
            description = "Keeps a steady ${settings.targetFps} fps. Adaptive quality only changes resolution and bitrate.",
            checked = settings.frameRateLock,
            onCheckedChange = onFrameRateLockChanged,
        )
        FrameRatePicker(
            selectedFps = settings.targetFps,
            enabled = settings.frameRateLock,
            onSelected = onTargetFpsChanged,
        )

        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "Connect from anywhere",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = "Relay URL for 9-digit IDs, support codes, and NAT traversal. Leave blank for LAN-only.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        SettingsTextField(
            value = settings.relayUrl,
            label = "Relay URL",
            placeholder = "https://relay.example.com",
            onValueChange = onRelayUrlChanged,
        )
        if (settings.relayOnboardingHint.isNotBlank()) {
            Text(
                text = settings.relayOnboardingHint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(top = 6.dp, bottom = 4.dp),
            )
        }
        SettingsToggle(
            title = "Reconnect after a drop",
            description = "Try once to resume if the connection blips during a session.",
            checked = settings.autoReconnectSessions,
            onCheckedChange = onAutoReconnectSessionsChanged,
        )
        Text(
            text = "Session transport",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
        )
        com.luminaflex.ui.components.LuminaTransportPreferencePicker(
            selected = settings.transportPreference,
            onSelected = onTransportPreferenceChanged,
            relaySessionContext = !settings.relayUrl.isNullOrBlank(),
        )
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "Viewer",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        SettingsToggle(
            title = "Smooth scaling",
            description = "Softens the image when the stream is resized to fit your window. Turn off for a crisp, pixel-sharp look.",
            checked = settings.smoothScaling,
            onCheckedChange = onSmoothScalingChanged,
        )

        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "Appearance",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(8.dp))
        ThemePicker(
            selected = settings.theme,
            onSelected = onThemeChanged,
        )

        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "Privacy",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = "End-to-end encryption",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 4.dp),
        )
        Text(
            text = "Your screen and input are encrypted between your devices. The relay only helps them find each other " +
                "and carries WebRTC signaling — it cannot decrypt the session. On first connect you verify the host " +
                "certificate (trust on first use). Web and native viewers use the same session key derived from that certificate.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline,
        )
        SettingsToggle(
            title = "Lock app with PIN",
            description = if (settings.hasPinSet) {
                "Ask for your PIN when you open LuminaFlex."
            } else {
                "Set a PIN below first."
            },
            checked = settings.requirePin,
            enabled = settings.hasPinSet,
            onCheckedChange = onRequirePinChanged,
        )
        TextButton(
            onClick = onSetPinRequested,
            modifier = Modifier.padding(vertical = 4.dp),
        ) {
            Text(if (settings.hasPinSet) "Change PIN" else "Set PIN")
        }
        SettingsToggle(
            title = "Unlock with Face ID or fingerprint",
            description = "Skip the PIN when your device recognizes you.",
            checked = settings.biometricUnlock,
            onCheckedChange = onBiometricUnlockChanged,
        )
        Text(
            text = "Connection security",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
        )
        Text(
            text = "Sessions use encrypted transport (TLS on the relay; QUIC, WebRTC, or future MOQ between devices). " +
                "The relay routes traffic but does not read your screen. Trust certificates on first connect " +
                "under Trusted devices below.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline,
        )
        Text(
            text = "Trusted devices",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
        )
        Text(
            text = if (settings.trustedHosts.isEmpty()) {
                "When empty, any device can connect. Add devices to restrict sessions."
            } else {
                "Only these devices can start a session with you."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline,
        )
        settings.trustedHosts.forEach { hostId ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = hostId,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                TextButton(onClick = { onRemoveTrustedHost(hostId) }) {
                    Text("Remove")
                }
            }
        }
        TextButton(
            onClick = onTrustLastConnectedHost,
            modifier = Modifier.padding(vertical = 4.dp),
        ) {
            Text(
                if (settings.lastConnectedHostId.isNullOrBlank()) {
                    "Trust last connected device"
                } else {
                    "Trust ${settings.lastConnectedHostId}"
                },
            )
        }
        SettingsToggle(
            title = "Quick actions on screen corners",
            description = "During a session, tap a corner for menu, privacy mode, watch-only, or disconnect.",
            checked = settings.hotCorners,
            onCheckedChange = onHotCornersChanged,
        )
        Text(
            text = "When someone disconnects from this device",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
        )
        HostPowerActionPicker(
            selected = settings.onDisconnectAction,
            onSelected = onOnDisconnectActionChanged,
        )

        if (supportsMenuBarIconSetting) {
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = "Background",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            SettingsToggle(
                title = menuBarIconSettingTitle(),
                description = menuBarIconSettingDescription(),
                checked = settings.menuBarIconEnabled,
                onCheckedChange = onMenuBarIconChanged,
            )
            if (supportsHideDockWhenBackgrounded) {
                SettingsToggle(
                    title = "Hide Dock icon when in background",
                    description = hideDockWhenBackgroundedDescription(),
                    checked = settings.hideDockWhenBackgrounded,
                    enabled = settings.menuBarIconEnabled,
                    onCheckedChange = onHideDockWhenBackgroundedChanged,
                )
            }
        }

        if (supportsHostMode && !showHostProminentOnHome) {
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = homeShareLinkLabel().removeSuffix("…"),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (prefersHostInTray) {
                Text(
                    text = desktopHostEntryHint(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
                )
            }
            HostModeButton(modifier = Modifier.padding(bottom = 8.dp))
        }

        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "Advanced",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        SettingsToggle(
            title = "Developer mode",
            description = "Interaction logs, verbose host output, and other debug tools.",
            checked = settings.developerMode,
            onCheckedChange = onDeveloperModeChanged,
        )
        if (settings.developerMode) {
            SettingsToggle(
                title = "Save interaction history",
                description = "Writes JSONL events locally for debugging. Nothing is uploaded.",
                checked = settings.auditLogging,
                onCheckedChange = onAuditLoggingChanged,
            )
            OutlinedButton(
                onClick = onExportConfigYaml,
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            ) {
                Text("Copy connectivity settings (YAML)")
            }
            DeveloperLogPath()
            Text(
                text = "TURN server (WAN)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
            )
            SettingsTextField(
                value = settings.turnUrl,
                label = "TURN URL",
                placeholder = "turn:turn.example.com:3478",
                onValueChange = onTurnUrlChanged,
            )
            SettingsTextField(
                value = settings.turnUsername,
                label = "TURN username",
                onValueChange = onTurnUsernameChanged,
            )
            SettingsTextField(
                value = settings.turnCredential,
                label = "TURN password",
                onValueChange = onTurnCredentialChanged,
            )
            Text(
                text = "Experimental session features",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
            )
            SettingsToggle(
                title = "Collaboration cursors",
                description = "Show collaborator pointers during native sessions.",
                checked = settings.collaboration,
                onCheckedChange = onCollaborationChanged,
            )
            SettingsToggle(
                title = "AI assist hooks",
                description = "Reserved for future session assist features.",
                checked = settings.aiAssist,
                onCheckedChange = onAiAssistChanged,
            )
            SettingsToggle(
                title = "RDP printing negotiation",
                description = "Advertise printing on compatible Windows RDP hosts.",
                checked = settings.printing,
                onCheckedChange = onPrintingChanged,
            )
        }
    }
}

@Composable
private fun HostPowerActionPicker(
    selected: HostPowerAction,
    onSelected: (HostPowerAction) -> Unit,
) {
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        HostPowerAction.entries.forEachIndexed { index, action ->
            SegmentedButton(
                selected = selected == action,
                onClick = { onSelected(action) },
                shape = SegmentedButtonDefaults.itemShape(index = index, count = HostPowerAction.entries.size),
            ) {
                Text(
                    when (action) {
                        HostPowerAction.NONE -> "None"
                        HostPowerAction.LOCK -> "Lock"
                        HostPowerAction.SLEEP -> "Sleep"
                        HostPowerAction.SHUTDOWN -> "Off"
                    },
                )
            }
        }
    }
}

private fun autoConnectDescription(settings: HomeSettingsState): String {
    val host = settings.lastConnectedHostName
    return when {
        host != null -> "Reconnects to $host when you launch Lumina."
        else -> "Connect to a computer once — then you can turn this on."
    }
}

@Composable
private fun SettingsToggle(
    title: String,
    description: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StreamQualityPicker(
    selected: StreamQualityPreset,
    onSelected: (StreamQualityPreset) -> Unit,
) {
    val options = listOf(
        StreamQualityPreset.AUTO to "Smart",
        StreamQualityPreset.BALANCED_1080P to "1080p",
        StreamQualityPreset.SHARP_4K to "4K",
        StreamQualityPreset.RETINA_5K to "5K",
        StreamQualityPreset.WIDE_P3 to "P3",
    )
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            options.take(3).forEachIndexed { index, (value, label) ->
                SegmentedButton(
                    selected = selected == value,
                    onClick = { onSelected(value) },
                    shape = SegmentedButtonDefaults.itemShape(index, 3),
                ) {
                    Text(label)
                }
            }
        }
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            options.drop(3).forEachIndexed { index, (value, label) ->
                SegmentedButton(
                    selected = selected == value,
                    onClick = { onSelected(value) },
                    shape = SegmentedButtonDefaults.itemShape(index, 2),
                ) {
                    Text(label)
                }
            }
        }
    }
    Spacer(modifier = Modifier.height(8.dp))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FrameRatePicker(
    selectedFps: Int,
    enabled: Boolean,
    onSelected: (Int) -> Unit,
) {
    val options = FrameRateOption.entries
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        options.forEachIndexed { index, option ->
            SegmentedButton(
                selected = selectedFps == option.fps,
                onClick = { onSelected(option.fps) },
                enabled = enabled,
                shape = SegmentedButtonDefaults.itemShape(index, options.size),
            ) {
                Text("${option.label} fps")
            }
        }
    }
    Spacer(modifier = Modifier.height(8.dp))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ThemePicker(
    selected: String,
    onSelected: (String) -> Unit,
) {
    val options = listOf("system" to "Auto", "light" to "Light", "dark" to "Dark")
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        options.forEachIndexed { index, (value, label) ->
            SegmentedButton(
                selected = selected == value,
                onClick = { onSelected(value) },
                shape = SegmentedButtonDefaults.itemShape(index, options.size),
            ) {
                Text(label)
            }
        }
    }
}

@Composable
private fun SettingsTextField(
    value: String,
    label: String,
    placeholder: String = "",
    onValueChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        placeholder = if (placeholder.isNotBlank()) {
            { Text(placeholder) }
        } else {
            null
        },
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        singleLine = true,
    )
}

@Composable
private fun DeveloperLogPath() {
    val logger: InteractionLogger = koinInject()
    Text(
        text = "Log file: ${logger.logFilePath()}",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.outline,
        modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
    )
}