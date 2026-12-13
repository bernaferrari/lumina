package com.lumina.ui.components.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.TransportPreference
import com.lumina.domain.model.availableIn
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.components.home.settingsLabel
import com.lumina.ui.platform.canDetectTailscale
import com.lumina.ui.res.*
import com.lumina.ui.viewmodel.HomeSettingsState
import org.jetbrains.compose.resources.stringResource

/** Connections page: remote access, reconnection, and advanced transport selection. */
@Composable
internal fun SettingsNetworkPage(
    settings: HomeSettingsState,
    savedRelayUrl: String,
    relayError: String?,
    onRelayUrlChanged: (String) -> Unit,
    onRelayUrlApplied: () -> Unit,
    onRelayUrlRemoved: () -> Unit,
    onTailscaleChanged: (Boolean) -> Unit,
    onTransportPreferenceChanged: (TransportPreference) -> Unit,
    updateSetting: ((LuminaConfig) -> LuminaConfig) -> Unit,
) {
    SettingsSectionHeader(
        title = stringResource(Res.string.ui_remote_access_66354a),
        subtitle = stringResource(Res.string.ui_reach_your_computers_beyond_the_local_ne_298ad0),
    )
    SettingsGroup {
        ConnectionServerSettings(
            address = settings.relayUrl,
            savedAddress = savedRelayUrl,
            onAddressChanged = onRelayUrlChanged,
            onSave = onRelayUrlApplied,
            onRemove = onRelayUrlRemoved,
            relayError = relayError,
        )
        if (canDetectTailscale || settings.tailscaleEnabled) {
            SettingsToggle(
                title = stringResource(Res.string.settings_tailscale),
                description = stringResource(Res.string.ui_reach_your_computers_through_your_privat_32d264),
                checked = settings.tailscaleEnabled,
                onCheckedChange = onTailscaleChanged,
            )
        } else {
            SettingsInfoRow(
                icon = OmarchyHomeIcons.Globe,
                title = stringResource(Res.string.ux_path_tailscale),
                description = stringResource(Res.string.settings_tailscale_external),
            )
        }
    }
    SettingsSectionHeader(
        title = stringResource(Res.string.ui_reliability_71d0ac),
        subtitle = null,
    )
    SettingsToggle(
        title = stringResource(Res.string.settings_reconnect),
        description = stringResource(Res.string.ui_reconnect_automatically_after_a_brief_ne_112a8b),
        checked = settings.autoReconnectSessions,
        onCheckedChange = { enabled ->
            updateSetting { it.copy(app = it.app.copy(autoReconnectSessions = enabled)) }
        },
        shape = settingsGroupShape(index = 0, count = 1),
    )
    var showAdvancedTransport by rememberSaveable { mutableStateOf(false) }
    SettingsDisclosure(stringResource(Res.string.ux_advanced_transport), showAdvancedTransport) {
        showAdvancedTransport =
            !showAdvancedTransport
    }
    if (showAdvancedTransport) {
        SettingsInputRow(
            label = stringResource(Res.string.relay_enrollment_token),
            description = stringResource(Res.string.relay_enrollment_token_help),
            value = settings.relayEnrollmentToken,
            password = true,
            onValueChange = { value ->
                updateSetting { it.copy(connectivity = it.connectivity.copy(relayEnrollmentToken = value.trim().ifBlank { null })) }
            },
        )
        val transport = settings.transportPreference.availableIn(settings.developerMode)
        SettingsSegmentedRow(
            title = stringResource(Res.string.settings_transport),
            description = transportSummary(transport),
            options = TransportPreference.entries.filter { it.availableIn(settings.developerMode) == it }
                .map { it to stringResource(it.settingsLabel) },
            selected = transport,
            onSelected = onTransportPreferenceChanged,
        )
    }
}

@Composable
private fun transportSummary(preference: TransportPreference): String = stringResource(
    when (preference) {
        TransportPreference.AUTO -> Res.string.aui_transport_auto_summary
        TransportPreference.QUIC -> Res.string.aui_transport_quic_summary
        TransportPreference.WEBRTC -> Res.string.aui_transport_webrtc_summary
        TransportPreference.MOQ -> Res.string.aui_transport_moq_summary
    },
)
