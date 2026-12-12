package com.lumina.ui.components

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.RemotePointerMode
import com.lumina.ui.components.settings.ConnectedChoiceRow
import com.lumina.ui.res.Res
import com.lumina.ui.res.common_ctrl_alt_enter_toggles_full_screen
import com.lumina.ui.res.common_on
import com.lumina.ui.res.common_unavailable
import com.lumina.ui.res.sui_pointer_mode
import com.lumina.ui.res.ui_on_130011
import com.lumina.ui.res.ui_session_f7f199
import com.lumina.ui.text.fill
import com.lumina.ui.theme.LuminaCorners
import com.lumina.ui.theme.LuminaIconSize
import org.jetbrains.compose.resources.stringResource

/** "More": every session tool, grouped, in the shared dialog frame. Disconnect sits apart at the end. */
@Composable
internal fun SessionToolsPanel(
    actions: List<SessionOverflowAction>,
    onDismiss: () -> Unit,
    pointerMode: RemotePointerMode? = null,
    onSelectPointerMode: ((RemotePointerMode) -> Unit)? = null,
    showPointerMode: Boolean = false,
    pointerEnabled: Boolean = true,
    typingModeChoice: (@Composable () -> Unit)? = null,
) {
    val l10nCtrlAltEnterToggles = stringResource(Res.string.common_ctrl_alt_enter_toggles_full_screen)
    val groups = actions.groupBy { it.group }.entries.sortedBy { it.key }.map { it.key to it.value }
    val bodyGroups = groups.filter { it.first != SessionToolGroup.End }
    val endGroups = groups.filter { it.first == SessionToolGroup.End }
    DialogHostConstraints { hostWidth, _ ->
        val hasRightGroups = bodyGroups.any { it.first == SessionToolGroup.Files || it.first == SessionToolGroup.Advanced }
        val twoColumns = hostWidth >= 760.dp && hasRightGroups
        LuminaConnectionDialog(
            title = stringResource(Res.string.ui_session_f7f199),
            onDismiss = onDismiss,
            maxPanelWidth = if (twoColumns) 720.dp else 440.dp,
        ) {
            val pointerSection: @Composable () -> Unit = {
                if (showPointerMode && pointerMode != null && onSelectPointerMode != null) {
                    SessionPointerModeSection(pointerMode, pointerEnabled, onSelectPointerMode)
                }
            }
            val inputWithChoices: @Composable (Pair<SessionToolGroup, List<SessionOverflowAction>>) -> Unit = { entry ->
                SessionToolGroupSection(entry.first, entry.second, onDismiss, leadingContent = typingModeChoice)
            }
            if (twoColumns) {
                val left = bodyGroups.filter { it.first == SessionToolGroup.Input || it.first == SessionToolGroup.Screen }
                val right = bodyGroups.filter { it.first == SessionToolGroup.Files || it.first == SessionToolGroup.Advanced }
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        pointerSection()
                        left.forEach { entry ->
                            if (entry.first == SessionToolGroup.Input) {
                                inputWithChoices(entry)
                            } else {
                                SessionToolGroupSection(entry.first, entry.second, onDismiss)
                            }
                        }
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        right.forEach { SessionToolGroupSection(it.first, it.second, onDismiss) }
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    pointerSection()
                    bodyGroups.forEach { entry ->
                        if (entry.first == SessionToolGroup.Input) {
                            inputWithChoices(entry)
                        } else {
                            SessionToolGroupSection(entry.first, entry.second, onDismiss)
                        }
                    }
                }
            }
            endGroups.forEach { (group, items) -> SessionToolGroupSection(group, items, onDismiss) }
            if (!com.lumina.ui.platform.prefersOnScreenKeyboard) {
                FormFieldHint(l10nCtrlAltEnterToggles)
            }
        }
    }
}

@Composable
internal fun SessionPointerModeSection(selected: RemotePointerMode, enabled: Boolean, onSelected: (RemotePointerMode) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        LuminaSectionLabel(
            stringResource(Res.string.sui_pointer_mode),
            Modifier.padding(start = 2.dp).semantics { heading() },
        )
        ConnectedChoiceRow(
            options = listOf(RemotePointerMode.ABSOLUTE, RemotePointerMode.TRACKPAD).map { it to it.localizedLabel() },
            selected = selected,
            enabled = enabled,
            onSelected = { if (it != selected) onSelected(it) },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
internal fun SessionToolGroupSection(
    group: SessionToolGroup,
    items: List<SessionOverflowAction>,
    onDismiss: () -> Unit,
    leadingContent: (@Composable () -> Unit)? = null,
) {
    val l10nOn = stringResource(Res.string.common_on)
    val l10nUnavailable = stringResource(Res.string.common_unavailable)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        group.title?.let { title ->
            LuminaSectionLabel(stringResource(title), Modifier.padding(start = 2.dp).semantics { heading() })
        }
        leadingContent?.invoke()
        LuminaChoiceGroup {
            items.forEachIndexed { index, action ->
                if (index > 0) LuminaChoiceDivider()
                val tint = when {
                    action.destructive -> MaterialTheme.colorScheme.error
                    action.selected -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .then(
                            if (action.isSwitch) {
                                Modifier.toggleable(
                                    value = action.selected,
                                    enabled = action.enabled,
                                    role = Role.Switch,
                                    onValueChange = { action.onClick() },
                                )
                            } else {
                                Modifier.clickable(enabled = action.enabled, role = Role.Button) {
                                    onDismiss()
                                    action.onClick()
                                }
                            },
                        )
                        .semantics {
                            if (action.selected && !action.isSwitch) stateDescription = l10nOn
                            if (!action.enabled) action.disabledReason?.let { stateDescription = l10nUnavailable.fill(it) }
                        }
                        .padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Icon(
                        action.icon,
                        null,
                        Modifier.size(LuminaIconSize.Medium),
                        tint = if (action.enabled) tint else tint.copy(alpha = 0.4f),
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            action.label,
                            style = MaterialTheme.typography.bodyMedium,
                            color = when {
                                !action.enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
                                action.destructive -> MaterialTheme.colorScheme.error
                                else -> MaterialTheme.colorScheme.onSurface
                            },
                        )
                        if (!action.enabled && action.disabledReason != null) {
                            Text(
                                action.disabledReason,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (action.isSwitch) {
                        Switch(checked = action.selected, onCheckedChange = null, enabled = action.enabled)
                    } else if (action.selected) {
                        Text(
                            stringResource(Res.string.ui_on_130011),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun SessionDockAction(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    enabled: Boolean = true,
    disabledReason: String? = null,
    inline: Boolean = true,
    iconOnly: Boolean = false,
) {
    val l10nOn = stringResource(Res.string.common_on)
    val l10nUnavailable = stringResource(Res.string.common_unavailable)
    val tint = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
        selected -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurface
    }
    Box(
        modifier
            .heightIn(min = 52.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            // An inset, rounded fill, so an active tool reads as a lit key inside the dock
            // rather than a slab cut against its border.
            .padding(4.dp)
            .background(
                if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else Color.Transparent,
                LuminaCorners.Control,
            )
            .semantics {
                // The visible label may be cut to fit its slot; screen readers always get it whole.
                contentDescription = label
                if (selected) stateDescription = l10nOn
                if (!enabled) disabledReason?.let { stateDescription = l10nUnavailable.fill(it) }
            },
        contentAlignment = Alignment.Center,
    ) {
        val text: @Composable () -> Unit = {
            Text(
                label,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Normal),
                color = tint,
                maxLines = 1,
                // A label wider than its slot is cut, centred, rather than spilling to one side.
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
        if (iconOnly) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(LuminaIconSize.Medium))
        } else if (inline) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(LuminaIconSize.Medium))
                text()
            }
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.padding(vertical = 8.dp),
            ) {
                Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(LuminaIconSize.Medium))
                text()
            }
        }
    }
}

/** A title-bar tool: icon with a short label, quiet until hovered. */
@Composable
internal fun SessionHeaderTool(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    enabled: Boolean = true,
    disabledReason: String? = null,
    selected: Boolean = false,
    showLabel: Boolean = true,
) {
    val tint = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
        selected -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    if (!showLabel) {
        LuminaTooltip(label) { SessionHeaderToolBody(label, icon, onClick, enabled, disabledReason, tint, showLabel = false) }
    } else {
        SessionHeaderToolBody(label, icon, onClick, enabled, disabledReason, tint, showLabel = true)
    }
}

@Composable
private fun SessionHeaderToolBody(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    enabled: Boolean,
    disabledReason: String?,
    tint: Color,
    showLabel: Boolean,
) {
    val l10nUnavailable = stringResource(Res.string.common_unavailable)
    val interaction = remember { MutableInteractionSource() }
    Row(
        // A 36dp tool in the title bar, with the full 48dp around it to click or tap; the
        // hover and press highlight stays on the visible tool.
        Modifier
            .clickable(interaction, indication = null, enabled = enabled, role = Role.Button, onClickLabel = label, onClick = onClick)
            .semantics {
                if (!showLabel) contentDescription = label
                if (!enabled) disabledReason?.let { stateDescription = l10nUnavailable.fill(it) }
            }
            .minimumInteractiveComponentSize()
            .clip(LuminaCorners.Control)
            .indication(interaction, LocalIndication.current)
            .heightIn(min = 36.dp)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(icon, null, Modifier.size(LuminaIconSize.Small), tint = tint)
        if (showLabel) {
            Text(
                label,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Normal),
                color = tint,
                maxLines = 1,
            )
        }
    }
}
