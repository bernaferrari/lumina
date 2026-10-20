package com.lumina.ui.components.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.domain.model.RemoteHost
import com.lumina.ui.components.LuminaChoiceDivider
import com.lumina.ui.components.LuminaChoiceGroup
import com.lumina.ui.components.LuminaChoiceRow
import com.lumina.ui.components.LuminaDialogText
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.stringResource

/** Discovery stays in context; an empty scan never looks like a dismissed action. */
@Composable
internal fun NearbyComputerResults(
    hosts: List<RemoteHost>,
    discovering: Boolean,
    error: String?,
    onRetry: () -> Unit,
    onSelect: (String) -> Unit,
    onAddress: () -> Unit,
) {
    LuminaDialogText(stringResource(Res.string.nearby_scope_help))
    Row(
        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }.padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        if (discovering) {
            CircularProgressIndicator(Modifier.padding(top = 1.dp).size(16.dp), strokeWidth = 1.6.dp)
        } else {
            Icon(
                if (error != null) OmarchyHomeIcons.Warning else OmarchyHomeIcons.Nearby,
                null,
                Modifier.padding(top = 1.dp).size(16.dp),
                tint = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                stringResource(
                    when {
                        discovering -> Res.string.nearby_searching_title
                        error != null -> Res.string.nearby_error_title
                        hosts.isEmpty() -> Res.string.nearby_empty_title
                        else -> Res.string.nearby_results_title
                    },
                ),
                style = MaterialTheme.typography.titleSmall.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.sp),
            )
            if (!discovering && (error != null || hosts.isEmpty())) {
                Text(
                    error ?: stringResource(Res.string.nearby_empty_help),
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, letterSpacing = 0.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    if (hosts.isNotEmpty()) {
        LuminaChoiceGroup {
            hosts.forEachIndexed { index, host ->
                if (index > 0) LuminaChoiceDivider()
                LuminaChoiceRow(
                    com.lumina.ui.text.computerDisplayName(host.displayName),
                    { onSelect(host.id) },
                    icon = host.homeDeviceIcon(),
                    detail = host.address,
                )
            }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        com.lumina.ui.components.OmarchyOutlinedButton(
            onClick = onRetry,
            enabled = !discovering,
            modifier = Modifier.heightIn(min = 44.dp),
            shape = androidx.compose.foundation.shape.RoundedCornerShape(4.dp),
        ) {
            Text(
                stringResource(Res.string.nearby_search_again),
                style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, letterSpacing = 0.sp),
            )
        }
        OmarchyTextButton(onClick = onAddress, modifier = Modifier.heightIn(min = 44.dp)) {
            Text(
                stringResource(Res.string.nearby_use_address),
                style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, letterSpacing = 0.sp),
            )
        }
    }
}
