package com.luminaflex.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ScrollState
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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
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
import com.luminaflex.domain.model.TransportPreference
import com.luminaflex.eventlog.InteractionLogger
import com.luminaflex.eventlog.RuntimeHealthRecorder
import com.luminaflex.ui.components.LuminaAmbientBackground
import com.luminaflex.ui.components.LuminaExpressiveDialog
import com.luminaflex.ui.components.settings.ConnectedChoiceRow
import com.luminaflex.ui.components.settings.SettingsActionRow
import com.luminaflex.ui.components.settings.SettingsGroupItem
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
import com.luminaflex.ui.platform.prefersSettingsDialog
import com.luminaflex.ui.platform.showHostProminentOnHome
import com.luminaflex.ui.platform.supportsHideDockWhenBackgrounded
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

private enum class SettingsPage(val route: String, val title: String, val summary: String, val icon: ImageVector) {
    Overview(
        route = "overview",
        title = "Settings",
        summary = "Make LuminaFlex work the way you do.",
        icon = Icons.Rounded.Tune,
    ),
    Streaming(
        route = "streaming",
        title = "Streaming",
        summary = "Picture quality, frame rate, codecs, and viewer rendering.",
        icon = Icons.Rounded.Speed,
    ),
    Network(
        route = "network",
        title = "Network & relay",
        summary = "Remote access, reconnect behavior, and transport selection.",
        icon = Icons.Rounded.Cloud,
    ),
    Security(
        route = "security",
        title = "Security & privacy",
        summary = "Access rules, app lock, privacy, and session limits.",
        icon = Icons.Rounded.Lock,
    ),
    TrustedDevices(
        route = "trusted-devices",
        title = "Trusted devices",
        summary = "Choose which devices may start a session.",
        icon = Icons.Rounded.Devices,
    ),
    App(
        route = "app",
        title = "Appearance & app",
        summary = "Theme and app behavior.",
        icon = Icons.Rounded.Palette,
    ),
    Advanced(
        route = "advanced",
        title = "Advanced",
        summary = "Diagnostics, TURN credentials, and experimental features.",
        icon = Icons.Rounded.Tune,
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
    viewModel: HomeViewModel = koinInject(),
) {
    val state by viewModel.container.stateFlow.collectAsState()
    val page = SettingsPage.fromRoute(section)
    var relayUrlDraft by remember(state.relayUrl) { mutableStateOf(state.relayUrl.orEmpty()) }
    var showSetPinDialog by remember { mutableStateOf(false) }

    TrackInteractionSurface(surface = "screen.settings")

    SetPinDialog(
        visible = showSetPinDialog,
        onDismiss = { showSetPinDialog = false },
        onConfirm = { pin ->
            viewModel.setAppPin(pin)
            showSetPinDialog = false
        },
    )

    LuminaAmbientBackground {
        Scaffold(
            containerColor = Color.Transparent,
            topBar = {
                TopAppBar(
                    title = {
                        Text(
                            text = page.title,
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = if (page == SettingsPage.Overview) "Back" else "Back to settings",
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
                    onPageChanged = { destination ->
                        if (destination == SettingsPage.Overview) onBack() else onOpenSection(destination.route)
                    },
                    settings = state.settings.copy(relayUrl = relayUrlDraft),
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
                    onAutoReconnectSessionsChanged = viewModel::setAutoReconnectSessions,
                    onTransportPreferenceChanged = viewModel::setTransportPreference,
                    onExportConfigYaml = viewModel::exportSettingsYaml,
                    onCodecPreferenceChanged = viewModel::setCodecPreference,
                    onResolutionCapChanged = viewModel::setResolutionCap,
                    onFrameRateCapChanged = viewModel::setFrameRateCap,
                    onAllowCidrListChanged = viewModel::setAllowCidrList,
                    onMaxSessionMinutesChanged = viewModel::setMaxSessionMinutes,
                    onIdleTimeoutMinutesChanged = viewModel::setIdleTimeoutMinutes,
                    showInlineHeader = false,
                    modifier = Modifier.widthIn(max = 760.dp).fillMaxHeight(),
                )
            }
        }
    }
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
    onRelayUrlApplied: () -> Unit = {},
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
            onDismissRequest = {
                if (page == SettingsPage.Overview) onDismiss() else page = SettingsPage.Overview
            },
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
                    AnimatedContent(
                        targetState = page,
                        modifier = Modifier.fillMaxWidth().weight(1f).clipToBounds(),
                        transitionSpec = {
                            if (targetState == SettingsPage.Overview) {
                                (
                                    slideInHorizontally(
                                        animationSpec = tween(180, easing = FastOutSlowInEasing),
                                        initialOffsetX = { -it / 12 },
                                    ) + fadeIn(tween(140))
                                    ) togetherWith
                                    (
                                        slideOutHorizontally(
                                            animationSpec = tween(180, easing = FastOutSlowInEasing),
                                            targetOffsetX = { it / 8 },
                                        ) + fadeOut(tween(120))
                                        )
                            } else {
                                (
                                    slideInHorizontally(
                                        animationSpec = tween(210, easing = FastOutSlowInEasing),
                                        initialOffsetX = { it / 10 },
                                    ) + fadeIn(tween(160))
                                    ) togetherWith fadeOut(tween(110))
                            }
                        },
                        label = "settingsPage",
                    ) { visiblePage ->
                        SettingsBody(
                            page = visiblePage,
                            onPageChanged = { page = it },
                            settings = settings,
                            savedRelayUrl = settings.relayUrl,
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
                            onRelayUrlApplied = onRelayUrlApplied,
                            onAutoReconnectSessionsChanged = onAutoReconnectSessionsChanged,
                            onTransportPreferenceChanged = onTransportPreferenceChanged,
                            onExportConfigYaml = onExportConfigYaml,
                            onCodecPreferenceChanged = onCodecPreferenceChanged,
                            onResolutionCapChanged = onResolutionCapChanged,
                            onFrameRateCapChanged = onFrameRateCapChanged,
                            onAllowCidrListChanged = onAllowCidrListChanged,
                            onMaxSessionMinutesChanged = onMaxSessionMinutesChanged,
                            onIdleTimeoutMinutesChanged = onIdleTimeoutMinutesChanged,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }
    } else {
        ModalBottomSheet(
            onDismissRequest = {
                if (page == SettingsPage.Overview) onDismiss() else page = SettingsPage.Overview
            },
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            AnimatedContent(
                targetState = page,
                modifier = Modifier.fillMaxWidth().clipToBounds(),
                transitionSpec = {
                    if (targetState == SettingsPage.Overview) {
                        (
                            slideInHorizontally(
                                animationSpec = tween(180, easing = FastOutSlowInEasing),
                                initialOffsetX = { -it / 12 },
                            ) + fadeIn(tween(140))
                            ) togetherWith
                            (
                                slideOutHorizontally(
                                    animationSpec = tween(180, easing = FastOutSlowInEasing),
                                    targetOffsetX = { it / 8 },
                                ) + fadeOut(tween(120))
                                )
                    } else {
                        (
                            slideInHorizontally(
                                animationSpec = tween(210, easing = FastOutSlowInEasing),
                                initialOffsetX = { it / 10 },
                            ) + fadeIn(tween(160))
                            ) togetherWith fadeOut(tween(110))
                    }
                },
                label = "settingsSheetPage",
            ) { visiblePage ->
                SettingsBody(
                    page = visiblePage,
                    onPageChanged = { page = it },
                    settings = settings,
                    savedRelayUrl = settings.relayUrl,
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
                    onRelayUrlApplied = onRelayUrlApplied,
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
}

@Composable
private fun SettingsBody(
    page: SettingsPage,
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
    onAutoReconnectSessionsChanged: (Boolean) -> Unit = {},
    onTransportPreferenceChanged: (com.luminaflex.domain.model.TransportPreference) -> Unit = {},
    onExportConfigYaml: () -> Unit = {},
    onCodecPreferenceChanged: (CodecPreference) -> Unit = {},
    onResolutionCapChanged: (ResolutionCap) -> Unit = {},
    onFrameRateCapChanged: (FrameRateCap) -> Unit = {},
    onAllowCidrListChanged: (String) -> Unit = {},
    onMaxSessionMinutesChanged: (Int) -> Unit = {},
    onIdleTimeoutMinutesChanged: (Int) -> Unit = {},
    showInlineHeader: Boolean = !prefersSettingsDialog,
    modifier: Modifier = Modifier,
) {
    val pageScrollState = remember(page) { ScrollState(0) }

    Column(
        modifier =
        modifier
            .verticalScroll(pageScrollState)
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (showInlineHeader && page == SettingsPage.Overview) {
            Text(
                text = page.title,
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        if (showInlineHeader && page == SettingsPage.Overview) {
            Text(
                text = page.summary,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(16.dp))
        }

        if (showInlineHeader && page != SettingsPage.Overview) {
            SettingsSubpageHeader(
                page = page,
                onBack = { onPageChanged(SettingsPage.Overview) },
            )
        }

        if (page == SettingsPage.Overview) {
            SettingsSectionHeader(
                title = "Connections",
                subtitle = "Discovery and startup behavior",
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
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

        if (page == SettingsPage.Overview || page == SettingsPage.Streaming) {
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
            SettingsSectionHeader(
                title = "Limits",
                subtitle = "Optional ceilings for slower connections.",
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                SettingsGroupItem(shape = settingsGroupShape(index = 0, count = 2)) {
                    Box(modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
                        SettingsChoiceField(
                            label = stringResource(Res.string.settings_resolution_cap),
                            selected = settings.resolutionCap,
                            options = ResolutionCap.entries.map { it to it.label },
                            onSelected = onResolutionCapChanged,
                        )
                    }
                }
                SettingsGroupItem(shape = settingsGroupShape(index = 1, count = 2)) {
                    Box(modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
                        SettingsChoiceField(
                            label = stringResource(Res.string.settings_frame_rate_cap),
                            selected = settings.frameRateCap,
                            options = FrameRateCap.entries.map { it to "${it.fps} fps" },
                            onSelected = onFrameRateCapChanged,
                        )
                    }
                }
            }
        }

        if (page == SettingsPage.Security) {
            SettingsSectionHeader(
                title = "Access limits",
                subtitle = "Restrict where sessions connect from and how long they stay open.",
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                SettingsTextField(
                    value = settings.allowCidrList,
                    label = "Allowed IP ranges · empty allows all",
                    placeholder = "192.168.1.0/24, 10.0.0.0/8",
                    shape = settingsGroupShape(index = 0, count = 3),
                    onValueChange = onAllowCidrListChanged,
                )
                SettingsDropdown(
                    label = "Session duration",
                    selected = settings.maxSessionMinutes,
                    options = sessionDurationOptions(),
                    shape = settingsGroupShape(index = 1, count = 3),
                    onSelected = onMaxSessionMinutesChanged,
                )
                SettingsDropdown(
                    label = "Idle timeout",
                    selected = settings.idleTimeoutMinutes,
                    options = idleTimeoutOptions(),
                    shape = settingsGroupShape(index = 2, count = 3),
                    onSelected = onIdleTimeoutMinutesChanged,
                )
            }
        }

        if (page == SettingsPage.Network) {
            SettingsSectionHeader(
                title = "Remote access",
                subtitle = "Reach your computers beyond the local network.",
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                SettingsTextField(
                    value = settings.relayUrl,
                    label = stringResource(Res.string.settings_relay_url),
                    placeholder = stringResource(Res.string.settings_relay_placeholder),
                    isError = settings.relayUrl.isNotBlank() && HomeConnectValidation.normalizeRelayUrl(settings.relayUrl) == null,
                    errorText = "Enter an http:// or https:// address.",
                    reserveSupportingSpace = true,
                    shape = settingsGroupShape(index = 0, count = 3),
                    onValueChange = onRelayUrlChanged,
                )
                SettingsToggle(
                    title = stringResource(Res.string.settings_tailscale),
                    description = "Reach devices through your private tailnet.",
                    checked = settings.tailscaleEnabled,
                    onCheckedChange = onTailscaleChanged,
                    shape = settingsGroupShape(index = 1, count = 3),
                )
                SettingsActionRow(
                    title = "Apply relay address",
                    description = "Reconnect discovery using this relay.",
                    onClick = onRelayUrlApplied,
                    shape = settingsGroupShape(index = 2, count = 3),
                    actionLabel = "Apply",
                    enabled =
                    HomeConnectValidation.normalizeRelayUrl(settings.relayUrl) != null &&
                        HomeConnectValidation.normalizeRelayUrl(settings.relayUrl) != savedRelayUrl.trimEnd('/'),
                )
            }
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
            SettingsSectionHeader(
                title = stringResource(Res.string.settings_transport),
                subtitle = transportSummary(settings.transportPreference),
            )
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = settingsGroupShape(index = 0, count = 1),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Box(modifier = Modifier.padding(14.dp)) {
                    ConnectedChoiceRow(
                        options =
                        listOf(
                            TransportPreference.AUTO to "Auto",
                            TransportPreference.QUIC to "QUIC",
                            TransportPreference.WEBRTC to "WebRTC",
                            TransportPreference.MOQ to "MoQ",
                        ),
                        selected = settings.transportPreference,
                        unselectedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        onSelected = onTransportPreferenceChanged,
                    )
                }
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

        if (page == SettingsPage.Overview || page == SettingsPage.App) {
            SettingsSectionHeader(
                title = stringResource(Res.string.settings_appearance),
                subtitle = null,
            )
            ThemePicker(
                selected = settings.theme,
                selectedAccent = settings.accent,
                onSelected = onThemeChanged,
                onAccentSelected = onAccentChanged,
            )
        }

        if (page == SettingsPage.Overview) {
            SettingsDirectory(onOpenPage = onPageChanged)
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
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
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
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = settingsGroupShape(index = 0, count = 1),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Lock,
                        contentDescription = null,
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
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                SettingsToggle(
                    title = stringResource(Res.string.settings_quick_corners),
                    description = "Tap a screen corner for session controls.",
                    checked = settings.hotCorners,
                    onCheckedChange = onHotCornersChanged,
                    shape = settingsGroupShape(index = 0, count = 2),
                )
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = settingsGroupShape(index = 1, count = 2),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "After a viewer disconnects",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        HostPowerActionPicker(
                            selected = settings.onDisconnectAction,
                            onSelected = onOnDisconnectActionChanged,
                        )
                    }
                }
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
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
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
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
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
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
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
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = settingsGroupShape(index = 0, count = 1),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                ) {
                    DeveloperLogPath(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
                }
                SettingsSectionHeader(
                    title = stringResource(Res.string.settings_turn_server),
                    subtitle = "Optional relay credentials for restricted networks.",
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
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
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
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
        title = "Device access",
        subtitle =
        if (settings.trustedHosts.isEmpty()) {
            "Any device can request a session until you add one here."
        } else {
            "Only trusted devices can start a session."
        },
    )
    if (settings.trustedHosts.isEmpty()) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = settingsGroupShape(index = 0, count = 1),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Devices,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("No trusted devices", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Connect once, then add that device here.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            settings.trustedHosts.forEachIndexed { index, hostId ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = settingsGroupShape(index = index, count = settings.trustedHosts.size),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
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
                        TextButton(onClick = { pendingRemoval = hostId }) {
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
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = settingsGroupShape(index = 0, count = 1),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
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
                description = "Allow this device to start future sessions.",
                onClick = onTrustLastConnectedHost,
                shape = settingsGroupShape(index = 0, count = 1),
                actionLabel = "Trust",
            )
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
                color = MaterialTheme.colorScheme.onSurface,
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
                    index = index,
                    count = destinations.size,
                    onClick = { onOpenPage(destination) },
                )
            }
        }
    }
}

@Composable
private fun SettingsDestinationRow(page: SettingsPage, index: Int, count: Int, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 80.dp),
        shape = settingsGroupShape(index = index, count = count),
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
        unselectedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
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

private fun transportSummary(preference: TransportPreference): String = when (preference) {
    TransportPreference.AUTO -> "Chooses the best path for each connection."
    TransportPreference.QUIC -> "Fastest for local networks and Tailscale."
    TransportPreference.WEBRTC -> "Most reliable through relays and restrictive networks."
    TransportPreference.MOQ -> "Experimental media streaming over QUIC."
}

@Composable
private fun SettingsSectionCard(title: String, subtitle: String?, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsSectionHeader(title = title, subtitle = subtitle)
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                content()
            }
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
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsSectionHeader(
            title = stringResource(Res.string.settings_picture_quality),
            subtitle = qualitySummary(settings.streamQualityPreset),
        )
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = settingsGroupShape(index = 0, count = if (expanded) 4 else 1),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Box(modifier = Modifier.padding(14.dp)) {
                    StreamQualityPicker(
                        selected = settings.streamQualityPreset,
                        onSelected = onStreamQualityChanged,
                    )
                }
            }
            if (expanded) {
                SettingsToggle(
                    title = stringResource(Res.string.settings_high_color),
                    description = "Wide color on supported displays. Uses more bandwidth.",
                    checked = settings.highQualityColor,
                    onCheckedChange = onHighQualityColorChanged,
                    shape = settingsGroupShape(index = 1, count = 4),
                )
                SettingsToggle(
                    title = stringResource(Res.string.settings_lock_fps),
                    description = stringResource(Res.string.settings_lock_fps_desc, settings.targetFps),
                    checked = settings.frameRateLock,
                    onCheckedChange = onFrameRateLockChanged,
                    shape = settingsGroupShape(index = 2, count = 4),
                )
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = settingsGroupShape(index = 3, count = 4),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Box(modifier = Modifier.padding(14.dp)) {
                        FrameRatePicker(
                            selectedFps = settings.targetFps,
                            enabled = settings.frameRateLock,
                            onSelected = onTargetFpsChanged,
                        )
                    }
                }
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

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun StreamQualityPicker(selected: StreamQualityPreset, onSelected: (StreamQualityPreset) -> Unit) {
    val visibleSelection = if (selected == StreamQualityPreset.WIDE_P3) StreamQualityPreset.SHARP_4K else selected
    val options =
        listOf(
            StreamQualityPreset.AUTO to "Smart",
            StreamQualityPreset.BALANCED_1080P to "1080p",
            StreamQualityPreset.SHARP_4K to "4K",
            StreamQualityPreset.RETINA_5K to "5K",
        )
    ConnectedChoiceRow(
        options = options,
        selected = visibleSelection,
        unselectedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        onSelected = onSelected,
    )
}

@Composable
private fun <T> SettingsChoiceField(label: String, selected: T, options: List<Pair<T, String>>, onSelected: (T) -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        ConnectedChoiceRow(
            options = options,
            selected = selected,
            unselectedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            onSelected = onSelected,
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun FrameRatePicker(selectedFps: Int, enabled: Boolean, onSelected: (Int) -> Unit) {
    ConnectedChoiceRow(
        options = FrameRateOption.entries.map { it.fps to "${it.label} fps" },
        selected = selectedFps,
        enabled = enabled,
        unselectedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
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
private fun <T> SettingsDropdown(
    label: String,
    selected: T,
    options: List<Pair<T, String>>,
    shape: Shape = settingsGroupShape(index = 0, count = 1),
    onSelected: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selectedLabel = options.firstOrNull { it.first == selected }?.second.orEmpty()
    Box {
        TextField(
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
                .height(64.dp),
            shape = shape,
            colors = settingsTextFieldColors(),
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
            shape = settingsGroupShape(index = 0, count = 2),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(14.dp),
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
            shape = settingsGroupShape(index = 1, count = 2),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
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
    TextField(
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
            .height(if (reserveSupportingSpace) 80.dp else 64.dp),
        shape = shape,
        singleLine = true,
        isError = isError,
        supportingText =
        if (reserveSupportingSpace) {
            { Text(if (isError) errorText.orEmpty() else " ") }
        } else {
            null
        },
        colors = settingsTextFieldColors(),
    )
}

@Composable
private fun settingsTextFieldColors() = TextFieldDefaults.colors(
    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    focusedIndicatorColor = Color.Transparent,
    unfocusedIndicatorColor = Color.Transparent,
    disabledIndicatorColor = Color.Transparent,
)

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
