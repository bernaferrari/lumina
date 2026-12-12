package com.lumina.ui.components.session

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.theme.LuminaIconSize

/** Essential controls communicate their action without requiring icon recognition. */
@Composable
internal fun CompanionLabeledButton(icon: ImageVector, label: String, onClick: () -> Unit, enabled: Boolean = true) {
    OmarchyTextButton(onClick = onClick, enabled = enabled, modifier = Modifier.widthIn(min = 56.dp).heightIn(min = 52.dp)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(icon, null, Modifier.size(LuminaIconSize.Medium))
            Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1)
        }
    }
}
