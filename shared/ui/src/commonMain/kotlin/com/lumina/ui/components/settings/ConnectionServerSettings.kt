package com.lumina.ui.components.settings

import androidx.compose.runtime.Composable
import com.lumina.ui.res.*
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
    val localizedSettingsRelayPlaceholder = stringResource(Res.string.settings_relay_placeholder)

    val hasSavedRelay = savedAddress.isNotBlank()
    val normalizedRelay = HomeConnectValidation.normalizeRelayUrl(address)
    val relayChanged = normalizedRelay != null && normalizedRelay != savedAddress.trimEnd('/')
    SettingsInputRow(
        label = stringResource(Res.string.ui_connection_server_d15504),
        description = if (hasSavedRelay && !relayChanged) "Lumina IDs use this server." else "Needed for Lumina IDs.",
        value = address,
        onValueChange = onAddressChanged,
        placeholder = localizedSettingsRelayPlaceholder,
        error = when {
            address.isNotBlank() && normalizedRelay == null -> "Enter an http:// or https:// address."
            hasSavedRelay && !relayChanged && relayError != null -> "Couldn’t reach this server: $relayError"
            else -> null
        },
        onSubmit = { if (relayChanged) onSave() },
        trailing = when {
            relayChanged -> ({ SettingsRowAction("Save", onSave) })
            hasSavedRelay && address.isNotBlank() -> ({ SettingsRowAction("Remove", onRemove, destructive = true) })
            else -> null
        },
    )
}
