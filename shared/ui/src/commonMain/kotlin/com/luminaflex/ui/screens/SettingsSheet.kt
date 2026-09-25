package com.luminaflex.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.AutoMode
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.luminaflex.domain.model.CodecPreference
import com.luminaflex.domain.model.FrameRateCap
import com.luminaflex.domain.model.FrameRateOption
import com.luminaflex.domain.model.HostPowerAction
import com.luminaflex.domain.model.ResolutionCap
import com.luminaflex.domain.model.StreamQualityPreset
import com.luminaflex.domain.model.TransportPreference
import com.luminaflex.eventlog.InteractionLogger
import com.luminaflex.eventlog.RuntimeHealthRecorder
import com.luminaflex.ui.components.LuminaExpressiveDialog
import com.luminaflex.ui.components.OmarchyDropdownMenu
import com.luminaflex.ui.components.settings.ConnectionServerSettings
import com.luminaflex.ui.components.OmarchyTextButton
import com.luminaflex.ui.components.settings.ConnectedChoiceRow
import com.luminaflex.ui.components.settings.SettingsActionRow
import com.luminaflex.ui.components.settings.SettingsChoice
import com.luminaflex.ui.components.settings.SettingsDisclosure
import com.luminaflex.ui.components.settings.SettingsGroup
import com.luminaflex.ui.components.settings.SettingsGroupItem
import com.luminaflex.ui.components.settings.SettingsRowText
import com.luminaflex.ui.components.settings.SettingsSegmentedRow
import com.luminaflex.ui.components.settings.settingsContainer
import com.luminaflex.ui.components.ConnectionFormField
import com.luminaflex.ui.components.home.OmarchyHomeIcons
import com.luminaflex.ui.components.settings.SettingsSectionHeader
import com.luminaflex.ui.components.settings.SettingsToggle
import com.luminaflex.ui.components.settings.settingsGroupShape
import com.luminaflex.ui.platform.HostModeButton
import com.luminaflex.ui.platform.TrackInteractionSurface
import com.luminaflex.ui.platform.desktopHostEntryHint
import com.luminaflex.ui.platform.hideDockWhenBackgroundedDescription
import com.luminaflex.ui.platform.homeShareLinkLabel
import com.luminaflex.ui.platform.menuBarIconSettingDescription
import com.luminaflex.ui.platform.menuBarIconSettingTitle
import com.luminaflex.ui.platform.prefersHostInTray
import com.luminaflex.ui.platform.showHostProminentOnHome
import com.luminaflex.ui.platform.supportsHideDockWhenBackgrounded
import com.luminaflex.ui.platform.supportsHostAccessPolicies
import com.luminaflex.ui.platform.supportsHostMode
import com.luminaflex.ui.platform.supportsHostNotificationSetting
import com.luminaflex.ui.platform.supportsMdnsDiscovery
import com.luminaflex.ui.platform.supportsMenuBarIconSetting
import com.luminaflex.ui.platform.supportsPhoneViewportSetting
import com.luminaflex.ui.res.*
import com.luminaflex.ui.security.SetPinDialog
import com.luminaflex.ui.security.TrustedDeviceRemovalPolicy
import com.luminaflex.ui.theme.luminaAccentSeed
import com.luminaflex.ui.theme.supportsDynamicAccent
import com.luminaflex.ui.viewmodel.HomeSettingsState
import com.luminaflex.ui.viewmodel.HomeViewModel
import com.luminaflex.ui.viewmodel.home.HomeConnectValidation
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject

internal enum class SettingsPage(val route: String, val title: String, val summary: String, val icon: ImageVector) {
    Overview(
        route = "overview",
        title = "Settings",
        summary = "Make LuminaFlex work the way you do.",
        icon = OmarchyHomeIcons.Sliders,
    ),
    Streaming(
        route = "streaming",
        title = "Picture & sound",
        summary = "Picture quality and smooth playback.",
        icon = OmarchyHomeIcons.Monitor,
    ),
    Network(
        route = "network",
        title = "Connections",
        summary = "Nearby computers, remote access, and reconnecting.",
        icon = OmarchyHomeIcons.Signal,
    ),
    Security(
        route = "security",
        title = "Sharing & privacy",
        summary = "App lock and access rules.",
        icon = OmarchyHomeIcons.Lock,
    ),
    TrustedDevices(
        route = "trusted-devices",
        title = "Trusted computers",
        summary = "Manage the computers you trust.",
        icon = OmarchyHomeIcons.Shield,
    ),
    App(
        route = "app",
        title = "Appearance",
        summary = "Themes, colors, and display mode.",
        icon = OmarchyHomeIcons.Theme,
    ),
    Advanced(
        route = "advanced",
        title = "Advanced",
        summary = "Diagnostics and additional connection options.",
        icon = OmarchyHomeIcons.Sliders,
    ),
    ;

    companion object {
        fun fromRoute(route: String?): SettingsPage = entries.firstOrNull { it.route == route } ?: Overview
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    section: String? = null,
    onOpenSection: (String) -> Unit = {},
    onOpenSavedComputers: (() -> Unit)? = null,
    viewModel: HomeViewModel = koinInject(),
) {
    val state by viewModel.container.stateFlow.collectAsState()
    val page = SettingsPage.fromRoute(section)
    var relayUrlDraft by remember(state.relayUrl) { mutableStateOf(state.relayUrl.orEmpty()) }
    var allowCidrDraft by remember(state.settings.allowCidrList) { mutableStateOf(state.settings.allowCidrList) }
    var showSetPinDialog by remember { mutableStateOf(false) }
    var confirmRelayRemoval by remember { mutableStateOf(false) }

    TrackInteractionSurface(surface = "screen.settings")

    SetPinDialog(
        visible = showSetPinDialog,
        onDismiss = { showSetPinDialog = false },
        onConfirm = { pin ->
            viewModel.setAppPin(pin)
            showSetPinDialog = false
        },
    )
    LuminaExpressiveDialog(
        visible = confirmRelayRemoval,
        onDismiss = { confirmRelayRemoval = false },
        title = "Remove connection server?",
        confirmLabel = "Remove",
        onConfirm = {
            relayUrlDraft = ""
            viewModel.clearRelayUrl()
            confirmRelayRemoval = false
        },
    ) {
        Text("Connection codes using this server will stop working. Nearby and Tailscale connections remain available.")
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Scaffold(
            containerColor = Color.Transparent,
            topBar = {
                TopAppBar(
                    title = {
                        Text(
                            text = page.title,
                            style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp, letterSpacing = (-0.3).sp),
                            fontWeight = FontWeight.Medium,
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(
                                imageVector = com.luminaflex.ui.components.home.OmarchyHomeIcons.Back,
                                contentDescription = if (page == SettingsPage.Overview) "Back" else "Back to settings",
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    },
                    colors = androidx.compose.material3.TopAppBarDefaults.topAppBarColors(
                        containerColor = Color.Transparent,
                        scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                    ),
                )
            },
        ) { padding ->
            Box(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.TopCenter,
            ) {
                SettingsBody(
                    page = page,
                    onOpenSavedComputers = onOpenSavedComputers,
                    onPageChanged = { destination ->
                        if (destination == SettingsPage.Overview) onBack() else onOpenSection(destination.route)
                    },
                    settings = state.settings.copy(relayUrl = relayUrlDraft, allowCidrList = allowCidrDraft),
                    savedRelayUrl = state.settings.relayUrl,
                    showHostNotificationToggle = supportsHostNotificationSetting,
                    onAutoFindDevicesChanged = viewModel::setAutoFindDevices,
                    onAutoConnectChanged = viewModel::setAutoConnectEnabled,
                    onTailscaleChanged = viewModel::setTailscaleEnabled,
                    onPhoneViewportChanged = viewModel::setPhoneViewportDefault,
                    onHostNotificationChanged = viewModel::setHostLiveNotification,
                    onThemeChanged = viewModel::setTheme,
                    onAccentChanged = viewModel::setAccent,
                    onStreamQualityChanged = viewModel::setStreamQualityPreset,
                    onHighQualityColorChanged = viewModel::setHighQualityColor,
                    onSmoothScalingChanged = viewModel::setSmoothScaling,
                    onFrameRateLockChanged = viewModel::setFrameRateLock,
                    onTargetFpsChanged = viewModel::setTargetFps,
                    onRequirePinChanged = { enabled ->
                        if (enabled && !state.settings.hasPinSet) {
                            showSetPinDialog = true
                        } else {
                            viewModel.setRequirePin(enabled)
                        }
                    },
                    onSetPinRequested = { showSetPinDialog = true },
                    onBiometricUnlockChanged = viewModel::setBiometricUnlock,
                    onAuditLoggingChanged = viewModel::setAuditLogging,
                    onDeveloperModeChanged = viewModel::setDeveloperMode,
                    onMenuBarIconChanged = viewModel::setMenuBarIconEnabled,
                    onHideDockWhenBackgroundedChanged = viewModel::setHideDockWhenBackgrounded,
                    onTurnUrlChanged = viewModel::setTurnUrl,
                    onTurnUsernameChanged = viewModel::setTurnUsername,
                    onTurnCredentialChanged = viewModel::setTurnCredential,
                    onCollaborationChanged = viewModel::setCollaboration,
                    onAiAssistChanged = viewModel::setAiAssist,
                    onPrintingChanged = viewModel::setPrinting,
                    onHotCornersChanged = viewModel::setHotCorners,
                    onOnDisconnectActionChanged = viewModel::setOnDisconnectAction,
                    onTrustLastConnectedHost = viewModel::trustLastConnectedHost,
                    onRemoveTrustedHost = viewModel::removeTrustedHost,
                    onRelayUrlChanged = { relayUrlDraft = it },
                    onRelayUrlApplied = {
                        val normalized = HomeConnectValidation.normalizeRelayUrl(relayUrlDraft)
                        if (normalized != null && normalized != state.settings.relayUrl.trimEnd('/')) {
                            viewModel.configureRelayUrl(normalized)
                        }
                    },
                    onRelayUrlRemoved = { confirmRelayRemoval = true },
                    onAutoReconnectSessionsChanged = viewModel::setAutoReconnectSessions,
                    onTransportPreferenceChanged = viewModel::setTransportPreference,
                    onExportConfigYaml = viewModel::exportSettingsYaml,
                    onCodecPreferenceChanged = viewModel::setCodecPreference,
                    onResolutionCapChanged = viewModel::setResolutionCap,
                    onFrameRateCapChanged = viewModel::setFrameRateCap,
                    onAllowCidrListChanged = { allowCidrDraft = it },
                    onAllowCidrListApplied = { viewModel.setAllowCidrList(allowCidrDraft) },
                    onMaxSessionMinutesChanged = viewModel::setMaxSessionMinutes,
                    onIdleTimeoutMinutesChanged = viewModel::setIdleTimeoutMinutes,
                    modifier = Modifier.widthIn(max = 680.dp).fillMaxHeight(),
                )
            }
        }
    }
}

@Composable
internal fun SettingsBody(
    page: SettingsPage,
    onOpenSavedComputers: (() -> Unit)? = null,
    onPageChanged: (SettingsPage) -> Unit,
    settings: HomeSettingsState,
    savedRelayUrl: String = settings.relayUrl,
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
    onRelayUrlApplied: () -> Unit = {},
    onRelayUrlRemoved: () -> Unit = {},
    onAutoReconnectSessionsChanged: (Boolean) -> Unit = {},
    onTransportPreferenceChanged: (com.luminaflex.domain.model.TransportPreference) -> Unit = {},
    onExportConfigYaml: () -> Unit = {},
    onCodecPreferenceChanged: (CodecPreference) -> Unit = {},
    onResolutionCapChanged: (ResolutionCap) -> Unit = {},
    onFrameRateCapChanged: (FrameRateCap) -> Unit = {},
    onAllowCidrListChanged: (String) -> Unit = {},
    onAllowCidrListApplied: () -> Unit = {},
    onMaxSessionMinutesChanged: (Int) -> Unit = {},
    onIdleTimeoutMinutesChanged: (Int) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val pageScrollState = remember(page) { ScrollState(0) }

    Column(
        modifier =
        modifier
            .verticalScroll(pageScrollState)
            .padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 40.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (page == SettingsPage.Overview) {
            SettingsDirectory(onOpenPage = onPageChanged, onOpenSavedComputers = onOpenSavedComputers)
            SettingsSectionHeader(
                title = "When Lumina opens",
                subtitle = null,
            )
            SettingsGroup {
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
                    shape = settingsGroupShape(index = 0, count = 2),
                )
                SettingsToggle(
                    title = stringResource(Res.string.settings_auto_connect),
                    description = autoConnectDescription(settings),
                    checked = settings.autoConnectEnabled,
                    enabled = settings.lastConnectedHostName != null,
                    onCheckedChange = onAutoConnectChanged,
                    shape = settingsGroupShape(index = 1, count = 2),
                )
            }
        }

        if (page == SettingsPage.Streaming) {
            PictureQualitySettingsGroup(
                settings = settings,
                expanded = page == SettingsPage.Streaming,
                onStreamQualityChanged = onStreamQualityChanged,
                onHighQualityColorChanged = onHighQualityColorChanged,
                onFrameRateLockChanged = onFrameRateLockChanged,
                onTargetFpsChanged = onTargetFpsChanged,
            )
        }

        if (page == SettingsPage.Streaming) {
            var showAdvancedVideo by remember { mutableStateOf(false) }
            SettingsDisclosure(stringResource(Res.string.ux_advanced_video), showAdvancedVideo) { showAdvancedVideo = !showAdvancedVideo }
            if (showAdvancedVideo) {
                SettingsSectionHeader(
                    title = "Codec",
                    subtitle = "Applied when you start your next session.",
                )
                SettingsGroupItem(
                    shape = settingsGroupShape(index = 0, count = 1),
                ) {
                    SettingsDropdown(
                        label = stringResource(Res.string.settings_codec),
                        selected = settings.codecPreference,
                        options = codecPreferenceOptions(),
                        onSelected = onCodecPreferenceChanged,
                    )
                }
            }
            SettingsSectionHeader(
                title = "Limits",
                subtitle = "Optional ceilings for slower connections.",
            )
            SettingsGroup {
                SettingsSegmentedRow(
                    title = stringResource(Res.string.settings_resolution_cap),
                    description = null,
                    selected = settings.resolutionCap,
                    options = ResolutionCap.entries.map { it to it.label },
                    onSelected = onResolutionCapChanged,
                )
                SettingsSegmentedRow(
                    title = stringResource(Res.string.settings_frame_rate_cap),
                    description = null,
                    selected = settings.frameRateCap,
                    options = FrameRateCap.entries.map { it to "${it.fps} fps" },
                    onSelected = onFrameRateCapChanged,
                )
            }
        }

        if (page == SettingsPage.Security && supportsHostAccessPolicies) {
            val cidrError = HostAccessPolicyValidation.error(settings.allowCidrList)
            SettingsSectionHeader(
                title = "Access limits",
                subtitle = "Restrict where sessions connect from and how long they stay open.",
            )
            SettingsGroup {
                SettingsTextField(
                    value = settings.allowCidrList,
                    label = "Allowed IP ranges · empty allows all",
                    placeholder = "192.168.1.0/24, 10.0.0.0/8",
                    isError = cidrError != null,
                    errorText = cidrError.orEmpty(),
                    reserveSupportingSpace = true,
                    shape = settingsGroupShape(index = 0, count = 4),
                    onValueChange = onAllowCidrListChanged,
                )
                SettingsDropdown(
                    label = "Session duration",
                    selected = settings.maxSessionMinutes,
                    options = sessionDurationOptions(),
                    shape = settingsGroupShape(index = 1, count = 4),
                    onSelected = onMaxSessionMinutesChanged,
                )
                SettingsDropdown(
                    label = "Idle timeout",
                    selected = settings.idleTimeoutMinutes,
                    options = idleTimeoutOptions(),
                    shape = settingsGroupShape(index = 2, count = 4),
                    onSelected = onIdleTimeoutMinutesChanged,
                )
                SettingsActionRow(
                    title = "Apply access limits",
                    description = "Used the next time sharing starts.",
                    onClick = onAllowCidrListApplied,
                    shape = settingsGroupShape(index = 3, count = 4),
                    actionLabel = "Apply",
                    enabled = cidrError == null,
                )
            }
        }

        if (page == SettingsPage.Network) {
            SettingsSectionHeader(
                title = "Remote access",
                subtitle = "Reach your computers beyond the local network.",
            )
            ConnectionServerSettings(
                address = settings.relayUrl,
                savedAddress = savedRelayUrl,
                onAddressChanged = onRelayUrlChanged,
                onSave = onRelayUrlApplied,
                onRemove = onRelayUrlRemoved,
            )
            SettingsSectionHeader(title = "Tailscale", subtitle = null)
            SettingsToggle(
                title = stringResource(Res.string.settings_tailscale),
                description = "Reach devices through your private tailnet.",
                checked = settings.tailscaleEnabled,
                onCheckedChange = onTailscaleChanged,
                shape = settingsGroupShape(index = 0, count = 1),
            )
            SettingsSectionHeader(
                title = "Reliability",
                subtitle = null,
            )
            SettingsToggle(
                title = stringResource(Res.string.settings_reconnect),
                description = "Reconnect automatically after a brief network interruption.",
                checked = settings.autoReconnectSessions,
                onCheckedChange = onAutoReconnectSessionsChanged,
                shape = settingsGroupShape(index = 0, count = 1),
            )
            var showAdvancedTransport by remember { mutableStateOf(false) }
            SettingsDisclosure(stringResource(Res.string.ux_advanced_transport), showAdvancedTransport) { showAdvancedTransport = !showAdvancedTransport }
            if (showAdvancedTransport) {
                SettingsSegmentedRow(
                    title = stringResource(Res.string.settings_transport),
                    description = transportSummary(settings.transportPreference),
                    options = buildList {
                        add(TransportPreference.AUTO to "Auto")
                        add(TransportPreference.QUIC to "QUIC")
                        add(TransportPreference.WEBRTC to "WebRTC")
                        if (settings.developerMode) add(TransportPreference.MOQ to "MoQ")
                    },
                    selected = if (!settings.developerMode && settings.transportPreference == TransportPreference.MOQ) {
                        TransportPreference.AUTO
                    } else {
                        settings.transportPreference
                    },
                    onSelected = onTransportPreferenceChanged,
                )
            }
        }

        if (page == SettingsPage.Streaming) {
            SettingsSectionHeader(
                title = stringResource(Res.string.settings_viewer),
                subtitle = null,
            )
            SettingsToggle(
                title = stringResource(Res.string.settings_smooth),
                description = "Smooth resized sessions. Turn off for pixel-sharp output.",
                checked = settings.smoothScaling,
                onCheckedChange = onSmoothScalingChanged,
                shape = settingsGroupShape(index = 0, count = 1),
            )
        }

        if (page == SettingsPage.App) {
            OmarchyThemePicker(
                selectedAccent = settings.accent,
                onAccentSelected = onAccentChanged,
                onModeSelected = onThemeChanged,
            )
            ThemePicker(
                selected = settings.theme,
                selectedAccent = settings.accent,
                onSelected = onThemeChanged,
                onAccentSelected = onAccentChanged,
            )
        }

        if (page == SettingsPage.Security) {
            SettingsSectionHeader(
                title = "App lock",
                subtitle = "Protect settings and saved connection details.",
            )
            if (!settings.hasPinSet) {
                SettingsActionRow(
                    title = "Set up app lock",
                    description = "Create a PIN to protect LuminaFlex on this device.",
                    onClick = onSetPinRequested,
                    shape = settingsGroupShape(index = 0, count = 1),
                )
            } else {
                SettingsGroup {
                    SettingsToggle(
                        title = "Require PIN",
                        description = "Ask for your PIN when LuminaFlex opens.",
                        checked = settings.requirePin,
                        onCheckedChange = onRequirePinChanged,
                        shape = settingsGroupShape(index = 0, count = 3),
                    )
                    SettingsActionRow(
                        title = "Change PIN",
                        description = "Replace the PIN used to unlock LuminaFlex.",
                        onClick = onSetPinRequested,
                        shape = settingsGroupShape(index = 1, count = 3),
                    )
                    SettingsToggle(
                        title = stringResource(Res.string.settings_biometric),
                        description = "Unlock with this device's biometric check.",
                        checked = settings.biometricUnlock,
                        enabled = settings.requirePin,
                        onCheckedChange = onBiometricUnlockChanged,
                        shape = settingsGroupShape(index = 2, count = 3),
                    )
                }
            }

            SettingsSectionHeader(
                title = "Session privacy",
                subtitle = "Screen, input, and clipboard data are encrypted end to end.",
            )
            SettingsGroupItem {
                Row(
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = OmarchyHomeIcons.Lock,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Encrypted by default", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Relays can route a session, but they cannot read it.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            SettingsSectionHeader(
                title = "Host protection",
                subtitle = "Controls available while this computer is being shared.",
            )
            SettingsGroup {
                SettingsToggle(
                    title = stringResource(Res.string.settings_quick_corners),
                    description = "Tap a screen corner for session controls.",
                    checked = settings.hotCorners,
                    onCheckedChange = onHotCornersChanged,
                    shape = settingsGroupShape(index = 0, count = 2),
                )
                SettingsSegmentedRow(
                    title = "After a viewer disconnects",
                    description = null,
                    options = HostPowerAction.entries.map { action ->
                        action to when (action) {
                            HostPowerAction.NONE -> "Nothing"
                            HostPowerAction.LOCK -> "Lock"
                            HostPowerAction.SLEEP -> "Sleep"
                            HostPowerAction.SHUTDOWN -> "Shut down"
                        }
                    },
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
            SettingsSectionHeader(
                title = stringResource(Res.string.settings_background),
                subtitle = "Keep LuminaFlex available without cluttering your desktop.",
            )
            SettingsGroup {
                SettingsToggle(
                    title = menuBarIconSettingTitle(),
                    description = menuBarIconSettingDescription(),
                    checked = settings.menuBarIconEnabled,
                    onCheckedChange = onMenuBarIconChanged,
                    shape = settingsGroupShape(index = 0, count = if (supportsHideDockWhenBackgrounded) 2 else 1),
                )
                if (supportsHideDockWhenBackgrounded) {
                    SettingsToggle(
                        title = "Hide Dock icon in background",
                        description = hideDockWhenBackgroundedDescription(),
                        checked = settings.hideDockWhenBackgrounded,
                        enabled = settings.menuBarIconEnabled,
                        onCheckedChange = onHideDockWhenBackgroundedChanged,
                        shape = settingsGroupShape(index = 1, count = 2),
                    )
                }
            }
        }

        if (page == SettingsPage.App && (supportsPhoneViewportSetting || showHostNotificationToggle)) {
            SettingsSectionHeader(
                title = "App behavior",
                subtitle = null,
            )
            SettingsGroup {
                if (supportsPhoneViewportSetting) {
                    SettingsToggle(
                        title = stringResource(Res.string.settings_phone_viewport),
                        description = "Open sessions in a compact, phone-sized window.",
                        checked = settings.phoneViewportDefault,
                        onCheckedChange = onPhoneViewportChanged,
                        shape = settingsGroupShape(index = 0, count = if (showHostNotificationToggle) 2 else 1),
                    )
                }
                if (showHostNotificationToggle) {
                    SettingsToggle(
                        title = stringResource(Res.string.settings_host_notif),
                        description = stringResource(Res.string.settings_host_notif_desc),
                        checked = settings.hostLiveNotification,
                        onCheckedChange = onHostNotificationChanged,
                        shape = settingsGroupShape(
                            index = if (supportsPhoneViewportSetting) 1 else 0,
                            count = if (supportsPhoneViewportSetting) 2 else 1,
                        ),
                    )
                }
            }
        }

        if (page == SettingsPage.Advanced) {
            SettingsSectionHeader(
                title = "Developer tools",
                subtitle = "Diagnostics and experimental features.",
            )
            SettingsToggle(
                title = stringResource(Res.string.settings_dev_mode),
                description = "Show tools intended for development and troubleshooting.",
                checked = settings.developerMode,
                onCheckedChange = onDeveloperModeChanged,
                shape = settingsGroupShape(index = 0, count = 1),
            )
            if (settings.developerMode) {
                SettingsSectionHeader(
                    title = "Diagnostics",
                    subtitle = "Local troubleshooting data and configuration.",
                )
                SettingsGroup {
                    SettingsToggle(
                        title = stringResource(Res.string.settings_save_history),
                        description = "Save a local history of connection events.",
                        checked = settings.auditLogging,
                        onCheckedChange = onAuditLoggingChanged,
                        shape = settingsGroupShape(index = 0, count = 2),
                    )
                    SettingsActionRow(
                        title = "Copy configuration",
                        description = "Copy a YAML snapshot for troubleshooting.",
                        onClick = onExportConfigYaml,
                        shape = settingsGroupShape(index = 1, count = 2),
                        actionLabel = "Copy",
                    )
                }
                SettingsGroupItem {
                    DeveloperLogPath(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
                }
                SettingsSectionHeader(
                    title = stringResource(Res.string.settings_turn_server),
                    subtitle = "Optional relay credentials for restricted networks.",
                )
                SettingsGroup {
                    SettingsTextField(
                        value = settings.turnUrl,
                        label = stringResource(Res.string.settings_turn_url),
                        placeholder = "turn:turn.example.com:3478",
                        shape = settingsGroupShape(index = 0, count = 3),
                        onValueChange = onTurnUrlChanged,
                    )
                    SettingsTextField(
                        value = settings.turnUsername,
                        label = stringResource(Res.string.settings_turn_user),
                        shape = settingsGroupShape(index = 1, count = 3),
                        onValueChange = onTurnUsernameChanged,
                    )
                    SettingsTextField(
                        value = settings.turnCredential,
                        label = stringResource(Res.string.settings_turn_pass),
                        shape = settingsGroupShape(index = 2, count = 3),
                        onValueChange = onTurnCredentialChanged,
                    )
                }
                SettingsSectionHeader(
                    title = stringResource(Res.string.settings_experimental),
                    subtitle = "Early features that may change.",
                )
                SettingsGroup {
                    SettingsToggle(
                        title = stringResource(Res.string.settings_collab),
                        description = stringResource(Res.string.settings_collab_desc),
                        checked = settings.collaboration,
                        onCheckedChange = onCollaborationChanged,
                        shape = settingsGroupShape(index = 0, count = 3),
                    )
                    SettingsToggle(
                        title = stringResource(Res.string.settings_ai),
                        description = stringResource(Res.string.settings_ai_desc),
                        checked = settings.aiAssist,
                        onCheckedChange = onAiAssistChanged,
                        shape = settingsGroupShape(index = 1, count = 3),
                    )
                    SettingsToggle(
                        title = stringResource(Res.string.settings_printing),
                        description = stringResource(Res.string.settings_printing_desc),
                        checked = settings.printing,
                        onCheckedChange = onPrintingChanged,
                        shape = settingsGroupShape(index = 2, count = 3),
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
    var pendingRemoval by remember { mutableStateOf<String?>(null) }
    val lastHost = settings.lastConnectedHostId?.trim()?.takeIf { it.isNotEmpty() }
    val lastHostIsTrusted = lastHost != null && settings.trustedHosts.any { it.equals(lastHost, ignoreCase = true) }

    pendingRemoval?.let { hostId ->
        LuminaExpressiveDialog(
            visible = true,
            onDismiss = { pendingRemoval = null },
            title = "Remove $hostId?",
            confirmLabel = stringResource(Res.string.remove),
            onConfirm = {
                onRemoveTrustedHost(hostId)
                pendingRemoval = null
            },
        ) {
            Text(
                text = TrustedDeviceRemovalPolicy.message(settings.trustedHosts.size),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    SettingsSectionHeader(
        title = "Remote computer trust",
        subtitle =
        if (settings.trustedHosts.isEmpty()) {
            "This app may connect to any computer until you add one here."
        } else {
            "This app may connect only to computers in this list."
        },
    )
    if (settings.trustedHosts.isEmpty()) {
        SettingsGroupItem {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = OmarchyHomeIcons.Computer,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("No trusted computers", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Connect once, then add that device here.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    } else {
        SettingsGroup {
            settings.trustedHosts.forEachIndexed { index, hostId ->
                SettingsGroupItem {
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
                                imageVector = OmarchyHomeIcons.Computer,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Text(hostId, style = MaterialTheme.typography.bodyLarge)
                        }
                        OmarchyTextButton(shape = MaterialTheme.shapes.small, onClick = { pendingRemoval = hostId }) {
                            Text(stringResource(Res.string.remove))
                        }
                    }
                }
            }
        }
    }

    when {
        lastHost == null -> Unit
        lastHostIsTrusted ->
            SettingsGroupItem {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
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
            }

        else ->
            SettingsActionRow(
                title = "Trust $lastHost",
                description = "Allow this app to connect to this computer.",
                onClick = onTrustLastConnectedHost,
                shape = settingsGroupShape(index = 0, count = 1),
                actionLabel = "Trust",
            )
    }
}

@Composable
private fun SettingsDirectory(onOpenPage: (SettingsPage) -> Unit, onOpenSavedComputers: (() -> Unit)?) {
    val destinations = listOf(
        SettingsPage.App,
        SettingsPage.Network,
        SettingsPage.Streaming,
        SettingsPage.Security,
        SettingsPage.TrustedDevices,
        SettingsPage.Advanced,
    )
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(4.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.5f))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f), RoundedCornerShape(4.dp)),
    ) {
        if (onOpenSavedComputers != null) {
            SettingsDestinationRow(
                icon = OmarchyHomeIcons.Computer,
                title = "Saved computers",
                summary = "Addresses, names, and colors.",
                onClick = onOpenSavedComputers,
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        }
        destinations.forEachIndexed { index, destination ->
            if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            SettingsDestinationRow(
                icon = destination.icon,
                title = destination.title,
                summary = destination.summary,
                onClick = { onOpenPage(destination) },
            )
        }
    }
}

@Composable
private fun SettingsDestinationRow(icon: ImageVector, title: String, summary: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).clickable(role = Role.Button, onClick = onClick)
            .padding(start = 16.dp, top = 12.dp, end = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.sp))
            Text(
                summary,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, letterSpacing = 0.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Icon(OmarchyHomeIcons.Forward, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun autoConnectDescription(settings: HomeSettingsState): String {
    val host = settings.lastConnectedHostName
    return when {
        host != null -> "Reconnects to $host when you launch Lumina."
        else -> "Connect to a computer once — then you can turn this on."
    }
}

private fun transportSummary(preference: TransportPreference): String = when (preference) {
    TransportPreference.AUTO -> "Chooses the best path for each connection."
    TransportPreference.QUIC -> "Fastest for local networks and Tailscale."
    TransportPreference.WEBRTC -> "Most reliable through relays and restrictive networks."
    TransportPreference.MOQ -> "Experimental media streaming over QUIC."
}

@Composable
private fun SettingsSectionCard(title: String, subtitle: String?, content: @Composable () -> Unit) {
    SettingsSectionHeader(title = title, subtitle = subtitle)
    SettingsGroupItem {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            content()
        }
    }
}

@Composable
private fun PictureQualitySettingsGroup(
    settings: HomeSettingsState,
    expanded: Boolean,
    onStreamQualityChanged: (StreamQualityPreset) -> Unit,
    onHighQualityColorChanged: (Boolean) -> Unit,
    onFrameRateLockChanged: (Boolean) -> Unit,
    onTargetFpsChanged: (Int) -> Unit,
) {
    SettingsSectionHeader(
        title = stringResource(Res.string.settings_picture_quality),
        subtitle = qualitySummary(settings.streamQualityPreset),
    )
    SettingsGroup {
        SettingsSegmentedRow(
            title = "Resolution",
            description = "Smart adapts to the connection.",
            options = listOf(
                StreamQualityPreset.AUTO to "Smart",
                StreamQualityPreset.BALANCED_1080P to "1080p",
                StreamQualityPreset.SHARP_4K to "4K",
                StreamQualityPreset.RETINA_5K to "5K",
            ),
            selected = if (settings.streamQualityPreset == StreamQualityPreset.WIDE_P3) StreamQualityPreset.SHARP_4K else settings.streamQualityPreset,
            onSelected = onStreamQualityChanged,
        )
        if (expanded) {
            SettingsToggle(
                title = stringResource(Res.string.settings_high_color),
                description = "Wide color on supported displays. Uses more bandwidth.",
                checked = settings.highQualityColor,
                onCheckedChange = onHighQualityColorChanged,
            )
            SettingsToggle(
                title = stringResource(Res.string.settings_lock_fps),
                description = stringResource(Res.string.settings_lock_fps_desc, settings.targetFps),
                checked = settings.frameRateLock,
                onCheckedChange = onFrameRateLockChanged,
            )
            if (settings.frameRateLock) {
                SettingsSegmentedRow(
                    title = "Frame rate",
                    description = null,
                    options = FrameRateOption.entries.map { it.fps to "${it.label} fps" },
                    selected = settings.targetFps,
                    onSelected = onTargetFpsChanged,
                )
            }
        }
    }
}

private fun qualitySummary(preset: StreamQualityPreset): String = when (preset) {
    StreamQualityPreset.AUTO -> "Adjusts automatically"
    StreamQualityPreset.BALANCED_1080P -> "Balanced 1080p"
    StreamQualityPreset.SHARP_4K -> "Sharper 4K"
    StreamQualityPreset.RETINA_5K -> "Maximum detail"
    StreamQualityPreset.WIDE_P3 -> "Sharper 4K · Wide color"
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
private fun <T> SettingsDropdown(
    label: String,
    selected: T,
    options: List<Pair<T, String>>,
    shape: Shape = settingsGroupShape(index = 0, count = 1),
    onSelected: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selectedLabel = options.firstOrNull { it.first == selected }?.second.orEmpty()
    Row(
        Modifier.fillMaxWidth().settingsContainer().heightIn(min = 60.dp)
            .clickable(role = Role.DropdownList) { expanded = true }
            .padding(start = 16.dp, end = 10.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SettingsRowText(label, null, Modifier.weight(1f))
        Box {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    selectedLabel,
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp, letterSpacing = 0.sp),
                    color = MaterialTheme.colorScheme.primary,
                )
                Icon(Icons.Rounded.ArrowDropDown, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            OmarchyDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { (value, optionLabel) ->
                    DropdownMenuItem(
                        text = { Text(optionLabel, style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp, letterSpacing = 0.sp)) },
                        trailingIcon = if (value == selected) {
                            { Icon(Icons.Rounded.Check, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary) }
                        } else {
                            null
                        },
                        onClick = {
                            onSelected(value)
                            expanded = false
                        },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ThemePicker(
    selected: String,
    selectedAccent: String,
    onSelected: (String) -> Unit,
    onAccentSelected: (String) -> Unit,
) {
    fun selectMode(mode: String) {
        // A named website palette owns its light/dark mode. Returning to an
        // explicit mode makes that choice clear and restores the base Omarchy accent.
        if (selectedAccent.startsWith("omarchy:")) onAccentSelected("omarchy")
        onSelected(mode)
    }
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
            addAll(listOf("omarchy", "cobalt", "cyan", "teal", "green", "amber", "orange", "rose", "violet"))
        }
    val effectiveSelectedAccent = if (!dynamicAccentAvailable && selectedAccent == "dynamic") "cobalt" else selectedAccent

    SettingsSectionHeader("Custom appearance", "Choose a display mode and accent instead of a theme.")
    SettingsGroup {
        SettingsSegmentedRow(
            title = "Display mode",
            description = null,
            options = modes.map { (value, label, _) -> value to label },
            // A named Omarchy theme owns its mode, so no mode is selected while one is active.
            selected = if (selectedAccent.startsWith("omarchy:")) "theme" else selected,
            onSelected = ::selectMode,
        )
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SettingsRowText("Accent", null)
            FlowRow(
                modifier = Modifier.fillMaxWidth().selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(0.dp),
                verticalArrangement = Arrangement.spacedBy(0.dp),
            ) {
                accents.forEach { accent ->
                    ThemeSwatch(
                        theme = accent,
                        seedColor = when (accent) {
                            "dynamic" -> null
                            "omarchy" -> com.luminaflex.ui.theme.defaultOmarchyWebsiteTheme(
                                dark = MaterialTheme.colorScheme.background.luminance() < 0.5f,
                            ).colorScheme().primary
                            else -> luminaAccentSeed(accent)
                        },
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
    val displayColor = seedColor ?: dynamicColor
    Column(
        modifier = Modifier.widthIn(min = 64.dp).clip(RoundedCornerShape(4.dp))
            .clickable(role = Role.RadioButton, onClick = onClick)
            .semantics { stateDescription = if (isSelected) "Selected" else "Not selected" }
            .padding(horizontal = 8.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Surface(shape = RoundedCornerShape(4.dp), color = displayColor, modifier = Modifier.size(28.dp)) {
            Box(contentAlignment = Alignment.Center) {
                if (isSelected) {
                    Icon(
                        OmarchyHomeIcons.Check,
                        contentDescription = null,
                        tint = if (displayColor.luminance() > 0.45f) Color.Black else Color.White,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
        Text(
            theme.replaceFirstChar { it.uppercase() },
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp, letterSpacing = 0.sp),
            color = if (isSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SettingsTextField(
    value: String,
    label: String,
    placeholder: String = "",
    isError: Boolean = false,
    errorText: String? = null,
    reserveSupportingSpace: Boolean = false,
    shape: Shape = settingsGroupShape(index = 0, count = 1),
    onValueChange: (String) -> Unit,
) {
    Box(Modifier.fillMaxWidth().settingsContainer().padding(horizontal = 16.dp, vertical = 12.dp)) {
        ConnectionFormField(
            value = value,
            onValueChange = onValueChange,
            label = label,
            placeholder = if (placeholder.isNotBlank()) ({ Text(placeholder) }) else null,
            isError = isError,
            supportingText = if (isError && !errorText.isNullOrBlank()) {
                {
                    Text(
                        errorText,
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, letterSpacing = 0.sp),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            } else {
                null
            },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun DeveloperLogPath(modifier: Modifier = Modifier) {
    val logger: InteractionLogger = koinInject()
    val healthRecorder: RuntimeHealthRecorder = koinInject()
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = "Runtime health: ${healthRecorder.healthFilePath()}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline,
        )
        Text(
            text = "Interaction log: ${logger.logFilePath()}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline,
        )
    }
}
