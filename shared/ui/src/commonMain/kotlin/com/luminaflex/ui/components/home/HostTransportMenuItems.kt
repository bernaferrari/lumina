package com.luminaflex.ui.components.home

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.TransportPreference
import com.luminaflex.domain.model.userLabel

/** The checked preference is the persisted host override, or the app default. */
@Composable
internal fun HostTransportMenuItems(selected: TransportPreference, onSelect: (TransportPreference) -> Unit) {
    TransportPreference.entries.forEach { preference ->
        val isSelected = preference == selected
        DropdownMenuItem(
            text = { Text("Transport: ${preference.userLabel()}") },
            modifier = Modifier.semantics {
                this.selected = isSelected
                role = Role.RadioButton
            },
            trailingIcon = {
                if (isSelected) Icon(Icons.Rounded.Check, null, Modifier.size(20.dp))
                else Spacer(Modifier.size(20.dp))
            },
            onClick = { onSelect(preference) },
        )
    }
}
