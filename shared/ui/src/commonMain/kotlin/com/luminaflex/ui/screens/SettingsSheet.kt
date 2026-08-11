package com.luminaflex.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.ArrowDropUp
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.luminaflex.domain.model.CodecPreference
import com.luminaflex.domain.model.FrameRateCap
import com.luminaflex.domain.model.FrameRateOption
import com.luminaflex.domain.model.HostPowerAction
import com.luminaflex.domain.model.ResolutionCap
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
import com.luminaflex.ui.platform.prefersSettingsDialog
import com.luminaflex.ui.platform.showHostProminentOnHome
import com.luminaflex.ui.platform.supportsHideDockWhenBackgrounded
import com.luminaflex.ui.platform.supportsHostMode
import com.luminaflex.ui.platform.supportsMdnsDiscovery
import com.luminaflex.ui.platform.supportsMenuBarIconSetting
import com.luminaflex.ui.platform.supportsPhoneViewportSetting
import com.luminaflex.ui.res.*
import com.luminaflex.ui.viewmodel.HomeSettingsState
import org.jetbrains.compose.resources.stringResource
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
    onCodecPreferenceChanged: (CodecPreference) -> Unit = {},
    onResolutionCapChanged: (ResolutionCap) -> Unit = {},
    onFrameRateCapChanged: (FrameRateCap) -> Unit = {},
    onAllowCidrListChanged: (String) -> Unit = {},
    onMaxSessionMinutesChanged: (Int) -> Unit = {},
    onIdleTimeoutMinutesChanged: (Int) -> Unit = {},
) {
    if (!visible) return

    TrackInteractionSurface(surface = "sheet.settings")

    if (prefersSettingsDialog) {
        Dialog(
            onDismissRequest = onDismiss,
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(
                modifier =
                Modifier
                    .fillMaxWidth(0.86f)
                    .widthIn(max = 720.dp)
                    .heightIn(max = 700.dp),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainer,
                tonalElevation = 6.dp,
                shadowElevation = 12.dp,
            ) {
                Column {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ) {
                        Row(
                            modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 24.dp, vertical = 20.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(Res.string.settings_title),
                                    style = MaterialTheme.typography.headlineMedium,
                                )
                                Text(
                                    text = stringResource(Res.string.settings_intro),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.78f),
                                )
                            }
                            FilledTonalButton(onClick = onDismiss) {
                                Text(stringResource(Res.string.settings_done))
                            }
                        }
                    }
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
                        onCodecPreferenceChanged = onCodecPreferenceChanged,
                        onResolutionCapChanged = onResolutionCapChanged,
                        onFrameRateCapChanged = onFrameRateCapChanged,
                        onAllowCidrListChanged = onAllowCidrListChanged,
                        onMaxSessionMinutesChanged = onMaxSessionMinutesChanged,
                        onIdleTimeoutMinutesChanged = onIdleTimeoutMinutesChanged,
                        modifier =
                        Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    )
                }
            }
        }
    } else {
        val sheetState = rememberModalBottomSheetState()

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
                onCodecPreferenceChanged = onCodecPreferenceChanged,
                onResolutionCapChanged = onResolutionCapChanged,
                onFrameRateCapChanged = onFrameRateCapChanged,
                onAllowCidrListChanged = onAllowCidrListChanged,
                onMaxSessionMinutesChanged = onMaxSessionMinutesChanged,
                onIdleTimeoutMinutesChanged = onIdleTimeoutMinutesChanged,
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
    onCodecPreferenceChanged: (CodecPreference) -> Unit = {},
    onResolutionCapChanged: (ResolutionCap) -> Unit = {},
    onFrameRateCapChanged: (FrameRateCap) -> Unit = {},
    onAllowCidrListChanged: (String) -> Unit = {},
    onMaxSessionMinutesChanged: (Int) -> Unit = {},
    onIdleTimeoutMinutesChanged: (Int) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var advancedExpanded by remember(settings.developerMode) { mutableStateOf(settings.developerMode) }

    Column(
        modifier =
        modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (!prefersSettingsDialog) {
            Text(
                text = stringResource(Res.string.settings_title),
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        if (!prefersSettingsDialog) {
            Text(
                text = stringResource(Res.string.settings_intro),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(16.dp))
        }

        SettingsSectionCard(
            title = "Connections",
            subtitle = "Discovery and startup behavior",
        ) {
            SettingsToggle(
                title = stringResource(Res.string.settings_auto_find),
                description =
                if (supportsMdnsDiscovery) {
                    stringResource(Res.string.settings_auto_find_desc)
                } else {
                    stringResource(Res.string.settings_auto_find_soon)
                },
                checked = settings.autoFindDevices,
                enabled = supportsMdnsDiscovery,
                onCheckedChange = onAutoFindDevicesChanged,
            )
            SettingsToggle(
                title = stringResource(Res.string.settings_auto_connect),
                description = autoConnectDescription(settings),
                checked = settings.autoConnectEnabled,
                enabled = settings.lastConnectedHostName != null,
                onCheckedChange = onAutoConnectChanged,
            )
            SettingsToggle(
                title = stringResource(Res.string.settings_tailscale),
                description = stringResource(Res.string.settings_tailscale_desc),
                checked = settings.tailscaleEnabled,
                onCheckedChange = onTailscaleChanged,
            )
            if (supportsPhoneViewportSetting) {
                SettingsToggle(
                    title = stringResource(Res.string.settings_phone_viewport),
                    description = stringResource(Res.string.settings_phone_viewport_desc),
                    checked = settings.phoneViewportDefault,
                    onCheckedChange = onPhoneViewportChanged,
                )
            }
            if (showHostNotificationToggle) {
                SettingsToggle(
                    title = stringResource(Res.string.settings_host_notif),
                    description = stringResource(Res.string.settings_host_notif_desc),
                    checked = settings.hostLiveNotification,
                    onCheckedChange = onHostNotificationChanged,
                )
            }
        }

        SettingsSectionCard(
            title = stringResource(Res.string.settings_picture_quality),
            subtitle = settings.streamQualitySummary,
            emphasized = true,
        ) {
            StreamQualityPicker(
                selected = settings.streamQualityPreset,
                onSelected = onStreamQualityChanged,
            )
            SettingsToggle(
                title = stringResource(Res.string.settings_high_color),
                description =
                if (supportsPhoneViewportSetting) {
                    "Full color depth and wide P3 when supported. Uses more bandwidth."
                } else {
                    "Full color depth and wide P3 on supported displays. Uses more bandwidth."
                },
                checked = settings.highQualityColor,
                onCheckedChange = onHighQualityColorChanged,
            )
            SettingsToggle(
                title = stringResource(Res.string.settings_lock_fps),
                description = stringResource(Res.string.settings_lock_fps_desc, settings.targetFps),
                checked = settings.frameRateLock,
                onCheckedChange = onFrameRateLockChanged,
            )
            FrameRatePicker(
                selectedFps = settings.targetFps,
                enabled = settings.frameRateLock,
                onSelected = onTargetFpsChanged,
            )
        }
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = stringResource(Res.string.settings_codec_caps),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = stringResource(Res.string.settings_codec_caps_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        SettingsDropdown(
            label = stringResource(Res.string.settings_codec),
            selected = settings.codecPreference,
            options = codecPreferenceOptions(),
            onSelected = onCodecPreferenceChanged,
        )
        SettingsDropdown(
            label = stringResource(Res.string.settings_resolution_cap),
            selected = settings.resolutionCap,
            options = ResolutionCap.entries.map { it to it.label },
            onSelected = onResolutionCapChanged,
        )
        SettingsDropdown(
            label = stringResource(Res.string.settings_frame_rate_cap),
            selected = settings.frameRateCap,
            options = FrameRateCap.entries.map { it to it.label },
            onSelected = onFrameRateCapChanged,
        )

        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "Security",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        SettingsTextField(
            value = settings.allowCidrList,
            label = "Allowed IP ranges (CIDR)",
            placeholder = "192.168.1.0/24, 10.0.0.0/8",
            onValueChange = onAllowCidrListChanged,
        )
        Text(
            text = "Leave empty to allow all connections",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline,
            modifier = Modifier.padding(bottom = 4.dp),
        )
        SettingsDropdown(
            label = "Maximum session duration",
            selected = settings.maxSessionMinutes,
            options = sessionDurationOptions(),
            onSelected = onMaxSessionMinutesChanged,
        )
        SettingsDropdown(
            label = "Auto-disconnect when idle",
            selected = settings.idleTimeoutMinutes,
            options = idleTimeoutOptions(),
            onSelected = onIdleTimeoutMinutesChanged,
        )

        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = stringResource(Res.string.settings_anywhere),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = stringResource(Res.string.settings_relay_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        SettingsTextField(
            value = settings.relayUrl,
            label = stringResource(Res.string.settings_relay_url),
            placeholder = stringResource(Res.string.settings_relay_placeholder),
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
            title = stringResource(Res.string.settings_reconnect),
            description = stringResource(Res.string.settings_reconnect_desc),
            checked = settings.autoReconnectSessions,
            onCheckedChange = onAutoReconnectSessionsChanged,
        )
        Text(
            text = stringResource(Res.string.settings_transport),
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
            text = stringResource(Res.string.settings_viewer),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        SettingsToggle(
            title = stringResource(Res.string.settings_smooth),
            description = stringResource(Res.string.settings_smooth_desc),
            checked = settings.smoothScaling,
            onCheckedChange = onSmoothScalingChanged,
        )

        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = stringResource(Res.string.settings_appearance),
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
            text = stringResource(Res.string.settings_privacy),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = stringResource(Res.string.settings_e2e),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 4.dp),
        )
        Text(
            text =
            "Your screen and input are encrypted between your devices. The relay only helps them find each other " +
                "and carries WebRTC signaling — it cannot decrypt the session. On first connect you verify the host " +
                "certificate (trust on first use). Web and native viewers use the same session key derived from that certificate.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline,
        )
        SettingsToggle(
            title = stringResource(Res.string.settings_lock_pin),
            description =
            if (settings.hasPinSet) {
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
            Text(if (settings.hasPinSet) stringResource(Res.string.settings_change_pin) else stringResource(Res.string.settings_set_pin))
        }
        SettingsToggle(
            title = stringResource(Res.string.settings_biometric),
            description = stringResource(Res.string.settings_biometric_desc),
            checked = settings.biometricUnlock,
            onCheckedChange = onBiometricUnlockChanged,
        )
        Text(
            text = stringResource(Res.string.settings_conn_security),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
        )
        Text(
            text =
            "Sessions use encrypted transport (TLS on the relay; QUIC, WebRTC, or future MOQ between devices). " +
                "The relay routes traffic but does not read your screen. Trust certificates on first connect " +
                "under Trusted devices below.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline,
        )
        Text(
            text = stringResource(Res.string.settings_trusted_devices),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
        )
        Text(
            text =
            if (settings.trustedHosts.isEmpty()) {
                "When empty, any device can connect. Add devices to restrict sessions."
            } else {
                "Only these devices can start a session with you."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline,
        )
        settings.trustedHosts.forEach { hostId ->
            Row(
                modifier =
                Modifier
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
                    Text(stringResource(Res.string.remove))
                }
            }
        }
        TextButton(
            onClick = onTrustLastConnectedHost,
            modifier = Modifier.padding(vertical = 4.dp),
        ) {
            Text(
                if (settings.lastConnectedHostId.isNullOrBlank()) {
                    stringResource(Res.string.settings_trust_last)
                } else {
                    "Trust ${settings.lastConnectedHostId}"
                },
            )
        }
        SettingsToggle(
            title = stringResource(Res.string.settings_quick_corners),
            description = stringResource(Res.string.settings_quick_corners_desc),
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
                text = stringResource(Res.string.settings_background),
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

        Surface(
            onClick = { advancedExpanded = !advancedExpanded },
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = if (advancedExpanded) 2.dp else 0.dp,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(Res.string.settings_advanced),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        text = stringResource(Res.string.settings_advanced_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    imageVector = if (advancedExpanded) Icons.Rounded.ArrowDropUp else Icons.Rounded.ArrowDropDown,
                    contentDescription = if (advancedExpanded) "Collapse advanced settings" else "Expand advanced settings",
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }
        if (advancedExpanded) {
            SettingsToggle(
                title = stringResource(Res.string.settings_dev_mode),
                description = stringResource(Res.string.settings_dev_mode_desc),
                checked = settings.developerMode,
                onCheckedChange = onDeveloperModeChanged,
            )
            if (settings.developerMode) {
                SettingsToggle(
                    title = stringResource(Res.string.settings_save_history),
                    description = stringResource(Res.string.settings_save_history_desc),
                    checked = settings.auditLogging,
                    onCheckedChange = onAuditLoggingChanged,
                )
                OutlinedButton(
                    onClick = onExportConfigYaml,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                ) {
                    Text(stringResource(Res.string.settings_copy_yaml))
                }
                DeveloperLogPath()
                Text(
                    text = stringResource(Res.string.settings_turn_server),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
                )
                SettingsTextField(
                    value = settings.turnUrl,
                    label = stringResource(Res.string.settings_turn_url),
                    placeholder = "turn:turn.example.com:3478",
                    onValueChange = onTurnUrlChanged,
                )
                SettingsTextField(
                    value = settings.turnUsername,
                    label = stringResource(Res.string.settings_turn_user),
                    onValueChange = onTurnUsernameChanged,
                )
                SettingsTextField(
                    value = settings.turnCredential,
                    label = stringResource(Res.string.settings_turn_pass),
                    onValueChange = onTurnCredentialChanged,
                )
                Text(
                    text = stringResource(Res.string.settings_experimental),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
                )
                SettingsToggle(
                    title = stringResource(Res.string.settings_collab),
                    description = stringResource(Res.string.settings_collab_desc),
                    checked = settings.collaboration,
                    onCheckedChange = onCollaborationChanged,
                )
                SettingsToggle(
                    title = stringResource(Res.string.settings_ai),
                    description = stringResource(Res.string.settings_ai_desc),
                    checked = settings.aiAssist,
                    onCheckedChange = onAiAssistChanged,
                )
                SettingsToggle(
                    title = stringResource(Res.string.settings_printing),
                    description = stringResource(Res.string.settings_printing_desc),
                    checked = settings.printing,
                    onCheckedChange = onPrintingChanged,
                )
            }
        }
    }
}

@Composable
private fun HostPowerActionPicker(selected: HostPowerAction, onSelected: (HostPowerAction) -> Unit) {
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
private fun SettingsSectionCard(title: String, subtitle: String, emphasized: Boolean = false, content: @Composable () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color =
        if (emphasized) {
            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.58f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        tonalElevation = if (emphasized) 2.dp else 0.dp,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = if (emphasized) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color =
                if (emphasized) {
                    MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.76f)
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.padding(bottom = 6.dp),
            )
            content()
        }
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
        modifier =
        Modifier
            .fillMaxWidth()
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            ).semantics(mergeDescendants = true) {
                contentDescription = title
                stateDescription = if (checked) "On" else "Off"
            }.padding(vertical = 10.dp),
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
            onCheckedChange = null,
            enabled = enabled,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StreamQualityPicker(selected: StreamQualityPreset, onSelected: (StreamQualityPreset) -> Unit) {
    val options =
        listOf(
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
private fun FrameRatePicker(selectedFps: Int, enabled: Boolean, onSelected: (Int) -> Unit) {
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

private fun codecPreferenceOptions(): List<Pair<CodecPreference, String>> = listOf(
    CodecPreference.AUTO to "Auto (recommended)",
    CodecPreference.H265 to "H265",
    CodecPreference.H264 to "H264",
    CodecPreference.AV1 to "AV1",
    CodecPreference.VP9 to "VP9",
)

private fun sessionDurationOptions(): List<Pair<Int, String>> = listOf(
    0 to "Unlimited",
    30 to "30 min",
    60 to "1 hour",
    120 to "2 hours",
    240 to "4 hours",
    480 to "8 hours",
)

private fun idleTimeoutOptions(): List<Pair<Int, String>> = listOf(
    0 to "Unlimited",
    5 to "5 min",
    10 to "10 min",
    15 to "15 min",
    30 to "30 min",
)

@Composable
private fun <T> SettingsDropdown(label: String, selected: T, options: List<Pair<T, String>>, onSelected: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val selectedLabel = options.firstOrNull { it.first == selected }?.second.orEmpty()
    Box {
        OutlinedTextField(
            value = selectedLabel,
            onValueChange = {},
            readOnly = true,
            singleLine = true,
            label = { Text(label) },
            trailingIcon = {
                Icon(
                    imageVector = if (expanded) Icons.Rounded.ArrowDropUp else Icons.Rounded.ArrowDropDown,
                    contentDescription = null,
                )
            },
            modifier =
            Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
        )
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            options.forEach { (value, optionLabel) ->
                DropdownMenuItem(
                    text = { Text(optionLabel) },
                    onClick = {
                        onSelected(value)
                        expanded = false
                    },
                )
            }
        }
        // Tap target over the read-only field; idempotent open avoids reopening on outside-dismiss.
        Box(
            modifier =
            Modifier
                .matchParentSize()
                .semantics {
                    contentDescription = label
                    stateDescription = selectedLabel
                }.clickable(role = Role.Button) { expanded = true },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ThemePicker(selected: String, onSelected: (String) -> Unit) {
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
private fun SettingsTextField(value: String, label: String, placeholder: String = "", onValueChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        placeholder =
        if (placeholder.isNotBlank()) {
            { Text(placeholder) }
        } else {
            null
        },
        modifier =
        Modifier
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
