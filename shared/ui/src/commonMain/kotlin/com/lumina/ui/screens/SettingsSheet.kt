package com.lumina.ui.screens

import com.lumina.ui.theme.LuminaIconSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.key
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.ui.components.LuminaExpressiveDialog
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.components.settings.SettingsAdvancedPage
import com.lumina.ui.components.settings.SettingsAppPage
import com.lumina.ui.components.settings.SettingsNetworkPage
import com.lumina.ui.components.settings.SettingsOverviewPage
import com.lumina.ui.components.settings.SettingsSecurityPage
import com.lumina.ui.components.settings.SettingsStreamingPage
import com.lumina.ui.components.settings.SettingsTrustedDevicesPage
import com.lumina.ui.platform.TrackInteractionSurface
import com.lumina.ui.res.*
import com.lumina.ui.security.SetPinDialog
import com.lumina.ui.text.asString
import com.lumina.ui.viewmodel.HomeViewModel
import com.lumina.ui.viewmodel.home.HomeConnectValidation
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    section: String? = null,
    onOpenSection: (String) -> Unit = {},
    onOpenSavedComputers: (() -> Unit)? = null,
    viewModel: HomeViewModel,
) {
    val l10nBack = stringResource(Res.string.back)
    val l10nBackToSettings = stringResource(Res.string.screens_back_to_settings)
    val page = SettingsPage.fromRoute(section)

    TrackInteractionSurface(surface = "screen.settings")

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Scaffold(
            containerColor = Color.Transparent,
            topBar = {
                // The system draws the title and back button when it owns navigation.
                if (com.lumina.ui.navigation.LocalNativeNavigation.current != null) return@Scaffold
                // The header shares the content column, so the back arrow and title line up
                // with the rows below instead of hugging the window edge.
                Box(Modifier.fillMaxWidth().statusBarsPadding(), contentAlignment = Alignment.TopCenter) {
                    Row(
                        modifier = Modifier.widthIn(
                            max = 680.dp,
                        ).fillMaxWidth().padding(start = 6.dp, end = 20.dp, top = 12.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        IconButton(onClick = onBack) {
                            Icon(
                                imageVector = OmarchyHomeIcons.Back,
                                contentDescription = if (page == SettingsPage.Overview) l10nBack else l10nBackToSettings,
                                modifier = Modifier.size(LuminaIconSize.Medium),
                            )
                        }
                        Text(
                            text = page.localizedTitle(),
                            style = MaterialTheme.typography.titleLarge.copy(letterSpacing = (-0.3).sp),
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.semantics { heading() },
                        )
                    }
                }
            },
        ) { padding ->
            // The bottom inset (home indicator, navigation bar) pads the scrolling content, not
            // the page: rows scroll under it to the window's edge instead of being cut off above it.
            val layoutDirection = LocalLayoutDirection.current
            Box(
                modifier = Modifier.fillMaxSize().padding(
                    start = padding.calculateStartPadding(layoutDirection),
                    top = padding.calculateTopPadding(),
                    end = padding.calculateEndPadding(layoutDirection),
                ),
                contentAlignment = Alignment.TopCenter,
            ) {
                SettingsBody(
                    page = page,
                    viewModel = viewModel,
                    onOpenSavedComputers = onOpenSavedComputers,
                    onPageChanged = { destination ->
                        if (destination == SettingsPage.Overview) onBack() else onOpenSection(destination.route)
                    },
                    modifier = Modifier.widthIn(max = 680.dp).fillMaxHeight(),
                    bottomInset = padding.calculateBottomPadding(),
                )
            }
        }
    }
}

/**
 * Router for the settings pages: owns the screen-local drafts and dialogs that must
 * outlive page switches, then delegates each [SettingsPage] to its composable in
 * `com.lumina.ui.components.settings`. Plain config writes go through
 * [HomeViewModel.updateSetting]; anything with side effects stays a view-model call.
 */
@Composable
internal fun SettingsBody(
    page: SettingsPage,
    viewModel: HomeViewModel,
    onOpenSavedComputers: (() -> Unit)? = null,
    onPageChanged: (SettingsPage) -> Unit = {},
    modifier: Modifier = Modifier,
    onComparePerformance: (() -> Unit)? = null,
    performanceUnavailableReason: String? = null,
    /** Window inset under the page's end, added inside the scrolling content. */
    bottomInset: Dp = 0.dp,
) {
    val l10nRemove = stringResource(Res.string.remove)
    val state by viewModel.container.stateFlow.collectAsState()
    var relayUrlDraft by remember(state.relayUrl) { mutableStateOf(state.relayUrl.orEmpty()) }
    var allowCidrDraft by remember(state.settings.allowCidrList) { mutableStateOf(state.settings.allowCidrList) }
    var showSetPinDialog by remember { mutableStateOf(false) }
    var confirmRelayRemoval by remember { mutableStateOf(false) }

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
        title = stringResource(Res.string.ui_remove_connection_server_13ba81),
        confirmLabel = l10nRemove,
        destructive = true,
        onConfirm = {
            relayUrlDraft = ""
            viewModel.clearRelayUrl()
            confirmRelayRemoval = false
        },
    ) {
        Text(stringResource(Res.string.ui_lumina_ids_on_this_server_will_stop_working_n_dffa95))
    }

    val pageScrollState = key(page) { rememberScrollState() }

    Column(
        modifier =
        modifier
            .imePadding()
            .verticalScroll(pageScrollState)
            .padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 40.dp + bottomInset),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val settings = state.settings.copy(relayUrl = relayUrlDraft, allowCidrList = allowCidrDraft)
        when (page) {
            SettingsPage.Updates -> com.lumina.ui.platform.PlatformUpdateSettings()
            SettingsPage.Overview -> SettingsOverviewPage(
                settings = settings,
                onPageChanged = onPageChanged,
                onOpenSavedComputers = onOpenSavedComputers,
                onAutoFindDevicesChanged = viewModel::setAutoFindDevices,
                updateSetting = viewModel::updateSetting,
            )

            SettingsPage.Streaming -> SettingsStreamingPage(
                settings = settings,
                updateSetting = viewModel::updateSetting,
                onStreamQualityChanged = viewModel::setStreamQualityPreset,
                onHighQualityColorChanged = viewModel::setHighQualityColor,
                onSmoothScalingChanged = viewModel::setSmoothScaling,
                onOpenSavedComputers = onOpenSavedComputers,
                onComparePerformance = onComparePerformance,
                performanceUnavailableReason = performanceUnavailableReason,
            )

            SettingsPage.Network -> SettingsNetworkPage(
                settings = settings,
                savedRelayUrl = state.settings.relayUrl,
                relayError = state.relayError?.asString(),
                onRelayUrlChanged = { relayUrlDraft = it },
                onRelayUrlApplied = {
                    val normalized = HomeConnectValidation.normalizeRelayUrl(relayUrlDraft)
                    if (normalized != null && normalized != state.settings.relayUrl.trimEnd('/')) {
                        viewModel.configureRelayUrl(normalized)
                    }
                },
                onRelayUrlRemoved = { confirmRelayRemoval = true },
                onTailscaleChanged = viewModel::setTailscaleEnabled,
                onTransportPreferenceChanged = viewModel::setTransportPreference,
                updateSetting = viewModel::updateSetting,
            )

            SettingsPage.Security -> SettingsSecurityPage(
                settings = settings,
                updateSetting = viewModel::updateSetting,
                onAllowCidrListChanged = { allowCidrDraft = it },
                onAllowCidrListApplied = { viewModel.setAllowCidrList(allowCidrDraft) },
                onRequirePinChanged = { enabled ->
                    if (enabled && !state.settings.hasPinSet) {
                        showSetPinDialog = true
                    } else {
                        viewModel.setRequirePin(enabled)
                    }
                },
                onSetPinRequested = { showSetPinDialog = true },
            )

            SettingsPage.TrustedDevices -> SettingsTrustedDevicesPage(
                settings = settings,
                hostNames = remember(state.hosts, state.savedHosts, state.addressBook) {
                    (
                        state.addressBook.associate { it.hostId to it.displayName } +
                            (state.hosts + state.savedHosts).associate { it.id to it.displayName }
                        )
                },
                savedComputers = remember(state.savedHosts, state.addressBook) {
                    state.savedHosts.associate { it.id to it.displayName } +
                        state.addressBook.associate { it.hostId to it.displayName }
                },
                onTrustHost = viewModel::trustHost,
                onRemoveTrustedHost = viewModel::removeTrustedHost,
            )

            SettingsPage.App -> SettingsAppPage(
                settings = settings,
                updateSetting = viewModel::updateSetting,
            )

            SettingsPage.Advanced -> SettingsAdvancedPage(
                settings = settings,
                updateSetting = viewModel::updateSetting,
                onExportConfigYaml = viewModel::exportSettingsYaml,
            )
        }
    }
}
