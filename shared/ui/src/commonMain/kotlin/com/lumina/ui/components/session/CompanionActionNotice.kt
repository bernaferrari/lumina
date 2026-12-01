package com.lumina.ui.components.session

import com.lumina.ui.theme.LuminaIconSize
import com.lumina.ui.theme.LuminaCorners
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.res.Res
import com.lumina.ui.res.session_dismiss_message
import org.jetbrains.compose.resources.stringResource

/** A readable action result. The session owns its lifetime; this surface only offers dismissal. */
@Composable
internal fun CompanionActionNotice(message: String, failed: Boolean, onDismiss: (() -> Unit)? = null, modifier: Modifier = Modifier) {
    if (message.isBlank()) return
    val scheme = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.widthIn(max = 520.dp).semantics { liveRegion = LiveRegionMode.Polite },
        shape = LuminaCorners.Pane,
        color = scheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, scheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = if (onDismiss == null) 12.dp else 4.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (failed) OmarchyHomeIcons.Warning else OmarchyHomeIcons.Info,
                contentDescription = null,
                tint = if (failed) scheme.error else scheme.onSurfaceVariant,
                modifier = Modifier.size(LuminaIconSize.Medium),
            )
            Text(
                text = message,
                modifier = Modifier.weight(1f).padding(vertical = 10.dp),
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurface,
            )
            if (onDismiss != null) {
                IconButton(onClick = onDismiss, modifier = Modifier.size(48.dp)) {
                    Icon(
                        imageVector = OmarchyHomeIcons.Close,
                        contentDescription = stringResource(Res.string.session_dismiss_message),
                        tint = scheme.onSurfaceVariant,
                        modifier = Modifier.size(LuminaIconSize.Medium),
                    )
                }
            }
        }
    }
}
