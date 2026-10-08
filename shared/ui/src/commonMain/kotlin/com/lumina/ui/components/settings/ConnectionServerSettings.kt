package com.lumina.ui.components.settings

import androidx.compose.runtime.Composable
import com.lumina.ui.viewmodel.home.HomeConnectValidation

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
    val hasSavedRelay = savedAddress.isNotBlank()
    val normalizedRelay = HomeConnectValidation.normalizeRelayUrl(address)
    val relayChanged = normalizedRelay != null && normalizedRelay != savedAddress.trimEnd('/')
    SettingsInputRow(
        label = "Connection server",
        description = if (hasSavedRelay && !relayChanged) "Connection codes use this server." else "Needed for connection codes.",
        value = address,
        onValueChange = onAddressChanged,
        placeholder = "e.g. https://lumina.example.com",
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
