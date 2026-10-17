package com.lumina.ui.components.settings

import androidx.compose.runtime.Composable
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
    val l10nNeededForLuminaIds = stringResource(Res.string.settings_needed_for_lumina_ids)
    val l10nEnterAnHttpOr = stringResource(Res.string.settings_enter_an_http_or_https_address)
    val l10nCouldnTReachThis = stringResource(Res.string.settings_couldn_t_reach_this_server)
    val l10nSave = stringResource(Res.string.settings_save)
    val l10nRemove = stringResource(Res.string.settings_remove)
    val localizedSettingsRelayPlaceholder = stringResource(Res.string.settings_relay_placeholder)

    val hasSavedRelay = savedAddress.isNotBlank()
    val normalizedRelay = HomeConnectValidation.normalizeRelayUrl(address)
    val relayChanged = normalizedRelay != null && normalizedRelay != savedAddress.trimEnd('/')
    SettingsInputRow(
        label = stringResource(Res.string.ui_connection_server_d15504),
        description = if (hasSavedRelay && !relayChanged) l10nLuminaIdsUseThis else l10nNeededForLuminaIds,
        value = address,
        onValueChange = onAddressChanged,
        placeholder = localizedSettingsRelayPlaceholder,
        error = when {
            address.isNotBlank() && normalizedRelay == null -> l10nEnterAnHttpOr
            hasSavedRelay && !relayChanged && relayError != null -> l10nCouldnTReachThis.fill(relayError)
            else -> null
        },
        onSubmit = { if (relayChanged) onSave() },
        trailing = when {
            relayChanged -> ({ SettingsRowAction(l10nSave, onSave) })
            hasSavedRelay && address.isNotBlank() -> ({ SettingsRowAction(l10nRemove, onRemove, destructive = true) })
            else -> null
        },
    )
}
