package com.lumina.ui.components.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.text.input.KeyboardType
import com.lumina.ui.res.*
import com.lumina.ui.text.fill
import com.lumina.ui.viewmodel.home.HomeConnectValidation
import org.jetbrains.compose.resources.stringResource

/** The relay address as one inline row. Save appears only for a valid change; Remove only when saved. */
@Composable
internal fun ConnectionServerSettings(
    address: String,
    savedAddress: String,
    onAddressChanged: (String) -> Unit,
    onSave: () -> Unit,
    onRemove: () -> Unit,
    relayError: String? = null,
) {
    val l10nLuminaIdsUseThis = stringResource(Res.string.settings_lumina_ids_use_this_server)
    val l10nEnterAnHttpOr = stringResource(Res.string.platform_enter_an_http_or_https_address)
    val l10nCouldnTReachThis = stringResource(Res.string.settings_couldn_t_reach_this_server)
    val l10nSave = stringResource(Res.string.common_save)
    val l10nRemove = stringResource(Res.string.remove)
    val localizedSettingsRelayPlaceholder = stringResource(Res.string.settings_relay_placeholder)

    val hasSavedRelay = savedAddress.isNotBlank()
    val normalizedRelay = HomeConnectValidation.normalizeRelayUrl(address)
    val showingSaved = hasSavedRelay && normalizedRelay == savedAddress.trim().trimEnd('/')
    val relayChanged = normalizedRelay != null && !showingSaved
    SettingsInputRow(
        label = stringResource(Res.string.ui_connection_server_d15504),
        description = l10nLuminaIdsUseThis,
        value = address,
        keyboardType = KeyboardType.Uri,
        onValueChange = onAddressChanged,
        placeholder = localizedSettingsRelayPlaceholder,
        error = when {
            address.isNotBlank() && normalizedRelay == null -> l10nEnterAnHttpOr
            showingSaved && relayError != null -> l10nCouldnTReachThis.fill(relayError)
            else -> null
        },
        onSubmit = { if (relayChanged) onSave() },
        trailing = when {
            relayChanged -> ({ SettingsRowAction(l10nSave, onSave) })
            showingSaved || (hasSavedRelay && address.isBlank()) -> ({ SettingsRowAction(l10nRemove, onRemove, destructive = true) })
            hasSavedRelay -> ({ SettingsRowAction(stringResource(Res.string.settings_revert_edit), { onAddressChanged(savedAddress) }) })
            else -> null
        },
    )
}
