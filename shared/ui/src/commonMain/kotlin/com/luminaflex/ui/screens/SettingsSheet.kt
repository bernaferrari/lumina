package com.luminaflex.ui.screens

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.ArrowDropUp
import androidx.compose.material.icons.rounded.AutoMode
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.ButtonGroupDefaults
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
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
import com.luminaflex.ui.theme.luminaAccentSeed
import com.luminaflex.ui.theme.supportsDynamicAccent
import com.luminaflex.ui.viewmodel.HomeSettingsState
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject

private enum class SettingsPage(val title: String, val summary: String, val icon: ImageVector) {
    Overview(
        title = "Settings",
        summary = "Make LuminaFlex work the way you do.",
        icon = Icons.Rounded.Tune,
    ),
    Streaming(
        title = "Streaming",
        summary = "Picture quality, frame rate, codecs, and viewer rendering.",
        icon = Icons.Rounded.Speed,
    ),
    Network(
        title = "Network & relay",
        summary = "Remote access, reconnect behavior, and transport selection.",
        icon = Icons.Rounded.Cloud,
    ),
    Security(
        title = "Security & privacy",
        summary = "Access rules, app lock, privacy, and session limits.",
        icon = Icons.Rounded.Lock,
    ),
    TrustedDevices(
        title = "Trusted devices",
        summary = "Choose which devices may start a session.",
        icon = Icons.Rounded.Devices,
    ),
    App(
        title = "Appearance & app",
        summary = "Theme and app behavior.",
        icon = Icons.Rounded.Palette,
    ),
    Advanced(
        title = "Advanced",
        summary = "Diagnostics, TURN credentials, and experimental features.",
        icon = Icons.Rounded.Tune,
    ),
}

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
    onAccentChanged: (String) -> Unit,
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
    var page by remember(visible) { mutableStateOf(SettingsPage.Overview) }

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
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ) {
                        Row(
                            modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 24.dp, vertical = 20.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (page == SettingsPage.Overview) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(Res.string.settings_title),
                                        style = MaterialTheme.typography.headlineMedium,
                                    )
                                    Text(
                                        text = stringResource(Res.string.settings_intro),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            } else {
                                SettingsSubpageHeader(
                                    page = page,
                                    onBack = { page = SettingsPage.Overview },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            FilledTonalButton(onClick = onDismiss) {
                                Text(stringResource(Res.string.settings_done))
                            }
                        }
                    }
                    SettingsBody(
                        page = page,
                        onPageChanged = { page = it },
                        settings = settings,
                        showHostNotificationToggle = showHostNotificationToggle,
                        onAutoFindDevicesChanged = onAutoFindDevicesChanged,
                        onAutoConnectChanged = onAutoConnectChanged,
                        onTailscaleChanged = onTailscaleChanged,
                        onPhoneViewportChanged = onPhoneViewportChanged,
                        onHostNotificationChanged = onHostNotificationChanged,
                        onThemeChanged = onThemeChanged,
                        onAccentChanged = onAccentChanged,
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
                page = page,
                onPageChanged = { page = it },
                settings = settings,
                showHostNotificationToggle = showHostNotificationToggle,
                onAutoFindDevicesChanged = onAutoFindDevicesChanged,
                onAutoConnectChanged = onAutoConnectChanged,
                onTailscaleChanged = onTailscaleChanged,
                onPhoneViewportChanged = onPhoneViewportChanged,
                onHostNotificationChanged = onHostNotificationChanged,
                onThemeChanged = onThemeChanged,
                onAccentChanged = onAccentChanged,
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
    page: SettingsPage,
    onPageChanged: (SettingsPage) -> Unit,
    settings: HomeSettingsState,
    showHostNotificationToggle: Boolean,
    onAutoFindDevicesChanged: (Boolean) -> Unit,
    onAutoConnectChanged: (Boolean) -> Unit,
    onTailscaleChanged: (Boolean) -> Unit,
    onPhoneViewportChanged: (Boolean) -> Unit,
    onHostNotificationChanged: (Boolean) -> Unit,
    onThemeChanged: (String) -> Unit,
    onAccentChanged: (String) -> Unit,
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
        if (!prefersSettingsDialog && page == SettingsPage.Overview) {
            Text(
                text = page.title,
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        if (!prefersSettingsDialog && page == SettingsPage.Overview) {
            Text(
                text = page.summary,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(16.dp))
        }

        if (!prefersSettingsDialog && page != SettingsPage.Overview) {
            SettingsSubpageHeader(
                page = page,
                onBack = { onPageChanged(SettingsPage.Overview) },
            )
        }

        if (page == SettingsPage.Overview) {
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
            }
        }

        if (page == SettingsPage.Overview || page == SettingsPage.Streaming) {
            SettingsSectionCard(
                title = stringResource(Res.string.settings_picture_quality),
                subtitle = settings.streamQualitySummary,
                emphasized = true,
            ) {
                StreamQualityPicker(
                    selected = settings.streamQualityPreset,
                    onSelected = onStreamQualityChanged,
                )
                if (page == SettingsPage.Streaming) {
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
            }
        }

        if (page == SettingsPage.Streaming) {
            SettingsSectionCard(
                title = stringResource(Res.string.settings_codec_caps),
                subtitle = stringResource(Res.string.settings_codec_caps_desc),
            ) {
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
            }
        }

        if (page == SettingsPage.Security) {
            SettingsSectionCard(
                title = "Session access",
                subtitle = "Choose who can connect and for how long.",
            ) {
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
            }
        }

        if (page == SettingsPage.Network) {
            SettingsSectionCard(
                title = stringResource(Res.string.settings_anywhere),
                subtitle = stringResource(Res.string.settings_relay_desc),
            ) {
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
                    title = stringResource(Res.string.settings_tailscale),
                    description = stringResource(Res.string.settings_tailscale_desc),
                    checked = settings.tailscaleEnabled,
                    onCheckedChange = onTailscaleChanged,
                )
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
            }
        }

        if (page == SettingsPage.Streaming) {
            SettingsSectionCard(
                title = stringResource(Res.string.settings_viewer),
                subtitle = "How the remote picture is rendered on this device.",
            ) {
                SettingsToggle(
                    title = stringResource(Res.string.settings_smooth),
                    description = stringResource(Res.string.settings_smooth_desc),
                    checked = settings.smoothScaling,
                    onCheckedChange = onSmoothScalingChanged,
                )
            }
        }

        if (page == SettingsPage.Overview || page == SettingsPage.App) {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (page == SettingsPage.Overview) {
                    Text(
                        text = stringResource(Res.string.settings_appearance),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
                ThemePicker(
                    selected = settings.theme,
                    selectedAccent = settings.accent,
                    onSelected = onThemeChanged,
                    onAccentSelected = onAccentChanged,
                )
            }
        }

        if (page == SettingsPage.Overview) {
            SettingsDirectory(onOpenPage = onPageChanged)
        }

        if (page == SettingsPage.Security) {
            SettingsSectionCard(
                title = stringResource(Res.string.settings_privacy),
                subtitle = stringResource(Res.string.settings_e2e),
            ) {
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
                    Text(
                        if (settings.hasPinSet) {
                            stringResource(
                                Res.string.settings_change_pin,
                            )
                        } else {
                            stringResource(Res.string.settings_set_pin)
                        },
                    )
                }
                SettingsToggle(
                    title = stringResource(Res.string.settings_biometric),
                    description = stringResource(Res.string.settings_biometric_desc),
                    checked = settings.biometricUnlock,
                    onCheckedChange = onBiometricUnlockChanged,
                )
                Text(
                    text = "Sessions are encrypted end to end. The relay routes traffic but cannot read the session.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline,
                )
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
            }
        }

        if (page == SettingsPage.TrustedDevices) {
            TrustedDevicesSettings(
                settings = settings,
                onTrustLastConnectedHost = onTrustLastConnectedHost,
                onRemoveTrustedHost = onRemoveTrustedHost,
            )
        }

        if (page == SettingsPage.App && supportsMenuBarIconSetting) {
            SettingsSectionCard(
                title = stringResource(Res.string.settings_background),
                subtitle = "Keep LuminaFlex available without cluttering your desktop.",
            ) {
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
        }

        if (page == SettingsPage.App && (supportsPhoneViewportSetting || showHostNotificationToggle)) {
            SettingsSectionCard(
                title = "App behavior",
                subtitle = "Choose how LuminaFlex behaves on this device.",
            ) {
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
        }

        if (page == SettingsPage.App && supportsHostMode && !showHostProminentOnHome) {
            SettingsSectionCard(
                title = homeShareLinkLabel().removeSuffix("…"),
                subtitle = "Let a trusted person connect to this device.",
            ) {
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
        }

        if (page == SettingsPage.Advanced) {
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
}

@Composable
private fun TrustedDevicesSettings(
    settings: HomeSettingsState,
    onTrustLastConnectedHost: () -> Unit,
    onRemoveTrustedHost: (String) -> Unit,
) {
    val lastHost = settings.lastConnectedHostId?.trim()?.takeIf { it.isNotEmpty() }
    val lastHostIsTrusted = lastHost != null && settings.trustedHosts.any { it.equals(lastHost, ignoreCase = true) }

    SettingsSectionCard(
        title = "Device access",
        subtitle =
        if (settings.trustedHosts.isEmpty()) {
            "Any device can request a session until you add one here."
        } else {
            "Only trusted devices can start a session."
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            settings.trustedHosts.forEachIndexed { index, hostId ->
                val isFirst = index == 0
                val isLast = index == settings.trustedHosts.lastIndex
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape =
                    RoundedCornerShape(
                        topStart = if (isFirst) 20.dp else 6.dp,
                        topEnd = if (isFirst) 20.dp else 6.dp,
                        bottomStart = if (isLast) 20.dp else 6.dp,
                        bottomEnd = if (isLast) 20.dp else 6.dp,
                    ),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                ) {
                    Row(
                        modifier = Modifier.padding(start = 16.dp, top = 10.dp, end = 8.dp, bottom = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Devices,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Text(hostId, style = MaterialTheme.typography.bodyLarge)
                        }
                        TextButton(onClick = { onRemoveTrustedHost(hostId) }) {
                            Text(stringResource(Res.string.remove))
                        }
                    }
                }
            }
        }

        when {
            lastHost == null ->
                Text(
                    text = "Connect to a device first. It will appear here afterward.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                )

            lastHostIsTrusted ->
                Row(
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = "$lastHost is trusted",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

            else ->
                FilledTonalButton(
                    onClick = onTrustLastConnectedHost,
                    modifier = Modifier.padding(top = 8.dp),
                ) {
                    Text("Trust $lastHost")
                }
        }
    }
}

@Composable
private fun SettingsSubpageHeader(page: SettingsPage, onBack: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Surface(
            onClick = onBack,
            modifier = Modifier.size(48.dp),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "Back to settings",
                )
            }
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = page.title,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = page.summary,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SettingsDirectory(onOpenPage: (SettingsPage) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = "More settings",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "Open a focused section when you need more control.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val destinations = SettingsPage.entries.filter { it != SettingsPage.Overview }
            destinations.forEachIndexed { index, destination ->
                SettingsDestinationRow(
                    page = destination,
                    isFirst = index == 0,
                    isLast = index == destinations.lastIndex,
                    onClick = { onOpenPage(destination) },
                )
            }
        }
    }
}

@Composable
private fun SettingsDestinationRow(page: SettingsPage, isFirst: Boolean, isLast: Boolean, onClick: () -> Unit) {
    val outerCorner = 24.dp
    val innerCorner = 6.dp
    val topCorner = if (isFirst) outerCorner else innerCorner
    val bottomCorner = if (isLast) outerCorner else innerCorner

    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 80.dp),
        shape = RoundedCornerShape(topCorner, topCorner, bottomCorner, bottomCorner),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, top = 14.dp, end = 12.dp, bottom = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Surface(
                modifier = Modifier.size(48.dp),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(page.icon, contentDescription = null)
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = page.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = page.summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                imageVector = Icons.Rounded.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun HostPowerActionPicker(selected: HostPowerAction, onSelected: (HostPowerAction) -> Unit) {
    ConnectedChoiceRow(
        options =
        HostPowerAction.entries.map { action ->
            action to
                when (action) {
                    HostPowerAction.NONE -> "None"
                    HostPowerAction.LOCK -> "Lock"
                    HostPowerAction.SLEEP -> "Sleep"
                    HostPowerAction.SHUTDOWN -> "Off"
                }
        },
        selected = selected,
        onSelected = onSelected,
    )
}

private fun autoConnectDescription(settings: HomeSettingsState): String {
    val host = settings.lastConnectedHostName
    return when {
        host != null -> "Reconnects to $host when you launch Lumina."
        else -> "Connect to a computer once — then you can turn this on."
    }
}

@Composable
private fun SettingsSectionCard(title: String, subtitle: String?, emphasized: Boolean = false, content: @Composable () -> Unit) {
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
            if (subtitle != null) {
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
            }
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
    Surface(
        modifier =
        Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clip(RoundedCornerShape(18.dp))
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            ).semantics(mergeDescendants = true) {
                contentDescription = title
                stateDescription = if (checked) "On" else "Off"
            },
        shape = RoundedCornerShape(18.dp),
        color =
        if (checked && enabled) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.42f)
        } else {
            Color.Transparent
        },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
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
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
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
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        StreamQualityOptionRow(
            options = options.take(3),
            selected = selected,
            onSelected = onSelected,
        )
        StreamQualityOptionRow(
            options = options.drop(3),
            selected = selected,
            onSelected = onSelected,
        )
    }
}

@Composable
private fun StreamQualityOptionRow(
    options: List<Pair<StreamQualityPreset, String>>,
    selected: StreamQualityPreset,
    onSelected: (StreamQualityPreset) -> Unit,
) {
    ConnectedChoiceRow(
        options = options,
        selected = selected,
        onSelected = onSelected,
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun <T> ConnectedChoiceRow(options: List<Pair<T, String>>, selected: T, enabled: Boolean = true, onSelected: (T) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
    ) {
        options.forEachIndexed { index, (value, label) ->
            val isSelected = selected == value
            ToggleButton(
                checked = isSelected,
                onCheckedChange = { checked -> if (checked) onSelected(value) },
                enabled = enabled,
                shapes =
                when (index) {
                    0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                    options.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                    else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                },
                colors =
                ToggleButtonDefaults.toggleButtonColors(
                    checkedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                    checkedContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ),
                modifier =
                Modifier
                    .weight(1f)
                    .semantics { role = Role.RadioButton },
            ) {
                Text(label, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun FrameRatePicker(selectedFps: Int, enabled: Boolean, onSelected: (Int) -> Unit) {
    ConnectedChoiceRow(
        options = FrameRateOption.entries.map { it.fps to "${it.label} fps" },
        selected = selectedFps,
        enabled = enabled,
        onSelected = onSelected,
    )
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
                .clip(RoundedCornerShape(12.dp))
                .semantics {
                    contentDescription = label
                    stateDescription = selectedLabel
                }.clickable(role = Role.Button) { expanded = true },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ThemePicker(selected: String, selectedAccent: String, onSelected: (String) -> Unit, onAccentSelected: (String) -> Unit) {
    val modes =
        listOf(
            Triple("light", "Light", Icons.Rounded.LightMode),
            Triple("dark", "Dark", Icons.Rounded.DarkMode),
            Triple("system", "Auto", Icons.Rounded.AutoMode),
        )
    val dynamicAccentAvailable = supportsDynamicAccent()
    val accents =
        buildList {
            if (dynamicAccentAvailable) add("dynamic")
            addAll(listOf("cobalt", "cyan", "teal", "green", "amber", "orange", "rose", "violet"))
        }
    val effectiveSelectedAccent = if (!dynamicAccentAvailable && selectedAccent == "dynamic") "cobalt" else selectedAccent

    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp, bottomStart = 6.dp, bottomEnd = 6.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                modes.forEachIndexed { index, (value, label, icon) ->
                    val isSelected = selected == value
                    ToggleButton(
                        checked = isSelected,
                        onCheckedChange = { checked -> if (checked) onSelected(value) },
                        shapes =
                        when (index) {
                            0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                            modes.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                            else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                        },
                        colors =
                        ToggleButtonDefaults.toggleButtonColors(
                            checkedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                            checkedContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        ),
                        modifier = Modifier.semantics { role = Role.RadioButton },
                    ) {
                        Icon(
                            imageVector = if (isSelected) Icons.Rounded.Check else icon,
                            contentDescription = null,
                            modifier = Modifier.size(ToggleButtonDefaults.IconSize),
                        )
                        Spacer(modifier = Modifier.size(ToggleButtonDefaults.IconSpacing))
                        Text(label, style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp, bottomStart = 24.dp, bottomEnd = 24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(0.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(0.dp),
            ) {
                accents.forEach { accent ->
                    ThemeSwatch(
                        theme = accent,
                        seedColor = if (accent == "dynamic") null else luminaAccentSeed(accent),
                        isSelected = effectiveSelectedAccent == accent,
                        dynamicColor = MaterialTheme.colorScheme.primary,
                        onClick = { onAccentSelected(accent) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ThemeSwatch(theme: String, seedColor: Color?, isSelected: Boolean, dynamicColor: Color, onClick: () -> Unit) {
    val isDynamic = theme == "dynamic"
    val displayColor = seedColor ?: dynamicColor
    val orbCornerFraction by animateFloatAsState(
        targetValue = if (isSelected) 0.5f else 0.26f,
        animationSpec = spring(dampingRatio = 0.7f, stiffness = 520f),
        label = "accentCorner_$theme",
    )
    val orbScale by animateFloatAsState(
        targetValue = if (isSelected) 1.02f else 0.86f,
        animationSpec = spring(dampingRatio = 0.56f, stiffness = 600f),
        label = "accentScale_$theme",
    )
    val orbRotation by animateFloatAsState(
        targetValue = if (isSelected) 8f else 0f,
        animationSpec = spring(dampingRatio = 0.66f, stiffness = 420f),
        label = "accentRotation_$theme",
    )
    val glowAlpha by animateFloatAsState(
        targetValue = if (isSelected) 1f else 0f,
        animationSpec = tween(durationMillis = 240, easing = FastOutSlowInEasing),
        label = "accentGlow_$theme",
    )
    val iconAlpha by animateFloatAsState(
        targetValue = if (isSelected || isDynamic) 1f else 0f,
        animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
        label = "accentIcon_$theme",
    )
    val interactionSource = remember { MutableInteractionSource() }

    Box(
        modifier =
        Modifier
            .size(50.dp)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            ).semantics {
                role = Role.RadioButton
                contentDescription = "$theme accent: ${if (isSelected) "selected" else "not selected"}"
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier =
            Modifier
                .size(56.dp)
                .graphicsLayer { alpha = glowAlpha }
                .drawBehind {
                    drawCircle(
                        color = displayColor.copy(alpha = 0.44f),
                        radius = size.minDimension * 0.5f,
                    )
                },
        )
        Box(
            modifier =
            Modifier
                .size(40.dp)
                .graphicsLayer {
                    scaleX = orbScale
                    scaleY = orbScale
                    rotationZ = orbRotation
                }.clip(RoundedCornerShape(percent = (orbCornerFraction * 100).toInt()))
                .indication(
                    interactionSource = interactionSource,
                    indication = ripple(bounded = true, radius = 18.dp, color = Color.White.copy(alpha = 0.32f)),
                ).background(displayColor),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier =
                Modifier
                    .fillMaxSize()
                    .background(
                        brush =
                        Brush.linearGradient(
                            colors = listOf(Color.White.copy(alpha = 0.28f), Color.Transparent),
                            start = Offset.Zero,
                            end = Offset(60f, 60f),
                        ),
                    ),
            )
            if (isSelected || isDynamic) {
                Icon(
                    imageVector = if (isSelected) Icons.Rounded.Check else Icons.Rounded.Palette,
                    contentDescription = null,
                    modifier =
                    Modifier
                        .size(if (isSelected) 18.dp else 16.dp)
                        .graphicsLayer {
                            alpha = iconAlpha
                            rotationZ = -orbRotation
                        },
                    tint = Color.White.copy(alpha = if (isSelected) 1f else 0.9f),
                )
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
