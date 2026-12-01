package com.lumina.ui.components.home

import com.lumina.ui.theme.LuminaIconSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.domain.model.TransportPreference
import com.lumina.domain.model.availableIn
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import com.lumina.ui.components.OmarchyDropdownMenuItem

internal val TransportPreference.settingsLabel: StringResource
    get() = when (this) {
        TransportPreference.AUTO -> Res.string.settings_auto
        TransportPreference.QUIC -> Res.string.settings_quic
        TransportPreference.WEBRTC -> Res.string.settings_webrtc
        TransportPreference.MOQ -> Res.string.settings_moq
    }

/** The checked preference is the persisted host override, or the app default. */
@Composable
internal fun HostTransportMenuItems(selected: TransportPreference, developerMode: Boolean, onSelect: (TransportPreference) -> Unit) {
    TransportPreference.entries.filter { it.availableIn(developerMode) == it }.forEach { preference ->
        val isSelected = preference == selected.availableIn(developerMode)
        OmarchyDropdownMenuItem(
            text = {
                Text(
                    stringResource(preference.settingsLabel),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                )
            },
            modifier = Modifier.semantics {
                this.selected = isSelected
                role = Role.RadioButton
            },
            contentPadding = PaddingValues(start = 46.dp, end = 12.dp),
            trailingIcon = {
                if (isSelected) {
                    Icon(OmarchyHomeIcons.Check, null, Modifier.size(LuminaIconSize.Small), tint = MaterialTheme.colorScheme.primary)
                } else {
                    Spacer(Modifier.size(16.dp))
                }
            },
            onClick = { onSelect(preference) },
        )
    }
}
