package com.lumina.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.theme.LuminaCorners
import com.lumina.ui.theme.LuminaIconSize

private val ChoiceShape = LuminaCorners.Pane

/** A bordered group of rows separated by hairlines — the one list style used in every dialog. */
@Composable
internal fun LuminaChoiceGroup(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.fillMaxWidth()
            .clip(ChoiceShape)
            .background(MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.5f))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f), ChoiceShape),
        content = content,
    )
}

@Composable
internal fun LuminaChoiceDivider() {
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
}

/** One destination in a [LuminaChoiceGroup]: icon, title, optional detail, and a chevron. */
@Composable
internal fun LuminaChoiceRow(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    detail: String? = null,
    enabled: Boolean = true,
    trailing: (@Composable () -> Unit)? = {
        Icon(OmarchyHomeIcons.Forward, null, Modifier.size(LuminaIconSize.Small), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    },
) {
    val alpha = if (enabled) 1f else 0.5f
    Row(
        modifier.fillMaxWidth()
            .heightIn(min = 60.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(LuminaIconSize.Medium), tint = MaterialTheme.colorScheme.primary.copy(alpha = alpha))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (detail != null) {
                Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = alpha),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        trailing?.invoke()
    }
}

/**
 * A text link inside dialog content that leads somewhere else. Its text sits flush with the
 * content edge, like [com.lumina.ui.components.settings.SettingsDisclosure], instead of
 * floating inside a button's padding.
 */
@Composable
internal fun LuminaInlineLink(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.clip(LuminaCorners.Control).clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp).padding(start = 2.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
        Icon(OmarchyHomeIcons.Forward, null, Modifier.size(LuminaIconSize.Small), tint = MaterialTheme.colorScheme.primary)
    }
}

/** Short explanatory copy inside dialogs; keeps body text one size and one color everywhere. */
@Composable
internal fun LuminaDialogText(text: String, modifier: Modifier = Modifier, muted: Boolean = true) {
    Text(
        text,
        modifier,
        style = MaterialTheme.typography.bodyMedium,
        color = if (muted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
    )
}

/**
 * The small label above a group of controls in a tool sheet ("Special keys", "System"). It
 * matches a text field's label, so a sheet's headings all read in one voice.
 */
@Composable
fun LuminaSectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
