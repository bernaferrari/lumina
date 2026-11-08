package com.lumina.ui.components.settings

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.ui.components.OmarchyDropdownMenu
import com.lumina.ui.components.OmarchyDropdownMenuItem
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.res.Res
import com.lumina.ui.res.settings_collapsed
import com.lumina.ui.res.settings_expanded
import com.lumina.ui.res.settings_off
import com.lumina.ui.res.settings_on
import org.jetbrains.compose.resources.stringResource

// ── Layout ──────────────────────────────────────────────────────────────────
//
// Settings use the same grouped list as the home screen: one bordered container per
// section, rows separated by hairlines. Rows inside a [SettingsGroup] are borderless;
// a row used on its own draws the group chrome itself, so it never looks unfinished.

private val SettingsShape = RoundedCornerShape(4.dp)
private val LocalInSettingsGroup = staticCompositionLocalOf { false }

/** Kept for call sites that still pass a position; groups now draw their own separators. */
internal fun settingsGroupShape(index: Int, count: Int): Shape = SettingsShape

@Composable
internal fun Modifier.settingsContainer(): Modifier = if (LocalInSettingsGroup.current) {
    this
} else {
    clip(SettingsShape)
        .background(MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.6f))
        .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f), SettingsShape)
}

/** A section's rows in one bordered container, with a hairline between each row. */
@Composable
internal fun SettingsGroup(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val dividerColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    val dividerOffsets = remember { mutableListOf<Int>() }
    CompositionLocalProvider(LocalInSettingsGroup provides true) {
        Layout(
            content = content,
            modifier = modifier.fillMaxWidth()
                .clip(SettingsShape)
                .background(MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.6f))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f), SettingsShape)
                .drawWithContent {
                    drawContent()
                    dividerOffsets.forEach { y ->
                        drawLine(dividerColor, Offset(0f, y + 0.5f), Offset(size.width, y + 0.5f), strokeWidth = 1f)
                    }
                },
        ) { measurables, constraints ->
            val width = constraints.maxWidth
            val placeables = measurables.map { it.measure(constraints.copy(minWidth = width, minHeight = 0)) }
                .filter { it.height > 0 }
            val gap = 1
            val height = placeables.sumOf { it.height } + gap * (placeables.size - 1).coerceAtLeast(0)
            layout(width, height) {
                dividerOffsets.clear()
                var y = 0
                placeables.forEachIndexed { index, placeable ->
                    if (index > 0) {
                        dividerOffsets.add(y)
                        y += gap
                    }
                    placeable.place(0, y)
                    y += placeable.height
                }
            }
        }
    }
}

@Composable
internal fun SettingsSectionHeader(title: String, subtitle: String?, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.padding(start = 2.dp, end = 2.dp, top = 14.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall.copy(
                fontSize = 13.sp,
                lineHeight = 18.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.sp,
            ),
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (subtitle != null) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 0.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** A custom row in a group: callers supply their own content and padding. */
@Composable
internal fun SettingsGroupItem(
    shape: Shape = SettingsShape,
    modifier: Modifier = Modifier,
    containerColor: Color = Color.Unspecified,
    content: @Composable () -> Unit,
) {
    Box(modifier.fillMaxWidth().settingsContainer()) { content() }
}

@Composable
internal fun SettingsRowText(title: String, description: String?, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val alpha = if (enabled) 1f else 0.5f
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall.copy(
                fontSize = 14.sp,
                lineHeight = 19.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.sp,
            ),
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha),
        )
        if (!description.isNullOrBlank()) {
            Text(
                description,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 17.sp, letterSpacing = 0.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = alpha),
            )
        }
    }
}

private val RowPadding = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)

/**
 * A row that states something rather than changing it (encryption, a build without updates):
 * an icon, then the same title and description type as every other row.
 */
@Composable
internal fun SettingsInfoRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    description: String?,
    iconTint: Color = MaterialTheme.colorScheme.primary,
) {
    Row(
        Modifier.fillMaxWidth().settingsContainer().heightIn(min = 60.dp).then(RowPadding),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(20.dp), tint = iconTint)
        SettingsRowText(title, description, Modifier.weight(1f))
    }
}

@Composable
internal fun SettingsActionRow(
    title: String,
    description: String,
    onClick: () -> Unit,
    shape: Shape = SettingsShape,
    actionLabel: String? = null,
    enabled: Boolean = true,
) {
    Row(
        modifier = Modifier.fillMaxWidth().settingsContainer().heightIn(min = 60.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .then(RowPadding),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SettingsRowText(title, description, Modifier.weight(1f), enabled)
        if (actionLabel == null) {
            Icon(OmarchyHomeIcons.Forward, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            Text(
                text = actionLabel,
                modifier = Modifier
                    .clip(SettingsShape)
                    .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = if (enabled) 0.8f else 0.3f), SettingsShape)
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, letterSpacing = 0.sp),
                color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
            )
        }
    }
}

@Composable
internal fun SettingsToggle(
    title: String,
    description: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
    shape: Shape = SettingsShape,
    containerColor: Color? = null,
) {
    LuminaSwitchRow(
        title = title,
        description = description,
        checked = checked,
        enabled = enabled,
        onCheckedChange = onCheckedChange,
        modifier = Modifier.settingsContainer().heightIn(min = 60.dp),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
    )
}

/**
 * A labelled on/off choice without its own container, for forms and panels. The whole row
 * toggles; the switch is the same squared [LuminaSwitch] the settings pages use.
 */
@Composable
internal fun LuminaSwitchRow(
    title: String,
    description: String?,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(vertical = 6.dp),
) {
    val l10nOn = stringResource(Res.string.settings_on)
    val l10nOff = stringResource(Res.string.settings_off)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
            .semantics(mergeDescendants = true) {
                contentDescription = title
                stateDescription = if (checked) l10nOn else l10nOff
            }
            .padding(contentPadding),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SettingsRowText(title, description, Modifier.weight(1f), enabled)
        LuminaSwitch(checked = checked, enabled = enabled, modifier = Modifier.clearAndSetSemantics {})
    }
}

/**
 * A squared switch in the Omarchy idiom: a flat track and a square knob, no shadows.
 * It is display-only; the whole row handles the toggle.
 */
@Composable
internal fun LuminaSwitch(checked: Boolean, enabled: Boolean = true, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val duration = if (com.lumina.ui.platform.reducedMotionRequested()) 0 else 160
    val track by animateColorAsState(
        when {
            !enabled -> colors.onSurface.copy(alpha = 0.08f)
            checked -> colors.primary
            else -> colors.onSurface.copy(alpha = 0.10f)
        },
        tween(duration),
    )
    val knob by animateColorAsState(
        when {
            !enabled -> colors.onSurface.copy(alpha = 0.3f)
            checked -> colors.onPrimary
            else -> colors.onSurfaceVariant
        },
        tween(duration),
    )
    val knobOffset by animateDpAsState(if (checked) 18.dp else 0.dp, tween(duration))
    Box(
        modifier
            .size(width = 38.dp, height = 20.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(track)
            .border(1.dp, if (checked && enabled) Color.Transparent else colors.outline.copy(alpha = 0.5f), RoundedCornerShape(3.dp))
            .padding(3.dp),
    ) {
        Box(Modifier.offset(x = knobOffset).size(14.dp).clip(RoundedCornerShape(2.dp)).background(knob))
    }
}

// ── Choices ─────────────────────────────────────────────────────────────────

/** Connected choices wrap as a group when their text and touch targets cannot fit one strip. */
@Composable
internal fun <T> ConnectedChoiceRow(
    options: List<Pair<T, String>>,
    selected: T,
    enabled: Boolean = true,
    unselectedContainerColor: Color? = null,
    modifier: Modifier = Modifier,
    onSelected: (T) -> Unit,
) {
    if (options.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    val choiceWidth = settingsChoiceMinimumWidth(options.map { it.second })
    BoxWithConstraints(modifier.selectableGroup()) {
        val columns = ((maxWidth + 1.dp) / (choiceWidth + 1.dp)).toInt().coerceIn(1, options.size)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            options.chunked(columns).forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .height(IntrinsicSize.Min)
                        .clip(SettingsShape)
                        .border(1.dp, colors.outline.copy(alpha = if (enabled) 0.6f else 0.3f), SettingsShape),
                ) {
                    row.forEachIndexed { index, (value, label) ->
                        if (index > 0) Box(Modifier.width(1.dp).fillMaxHeight().background(colors.outline.copy(alpha = 0.35f)))
                        SettingsChoice(
                            selected = selected == value,
                            onClick = { onSelected(value) },
                            enabled = enabled,
                            unselectedContainerColor = unselectedContainerColor ?: Color.Transparent,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                label,
                                modifier = Modifier.fillMaxWidth(),
                                style = settingsChoiceTextStyle(),
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun settingsChoiceTextStyle() = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, letterSpacing = 0.sp)

@Composable
private fun settingsChoiceMinimumWidth(labels: List<String>): Dp {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val style = settingsChoiceTextStyle()
    val labelWidth = labels.maxOfOrNull { measurer.measure(it, style, softWrap = false, maxLines = 1).size.width } ?: 0
    return maxOf(48.dp, with(density) { labelWidth.toDp() } + 16.dp)
}

/** One segment of a [ConnectedChoiceRow], or a standalone selectable chip. */
@Composable
internal fun SettingsChoice(
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    unselectedContainerColor: Color = Color.Transparent,
    content: @Composable RowScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val duration = if (com.lumina.ui.platform.reducedMotionRequested()) 0 else 140
    val background by animateColorAsState(
        if (selected) colors.primary.copy(alpha = if (enabled) 0.18f else 0.08f) else unselectedContainerColor,
        tween(duration),
    )
    val contentColor by animateColorAsState(
        when {
            !enabled -> colors.onSurface.copy(alpha = 0.38f)
            selected -> colors.primary
            else -> colors.onSurfaceVariant
        },
        tween(duration),
    )
    androidx.compose.runtime.CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides contentColor) {
        Row(
            modifier.heightIn(min = 48.dp).background(background)
                .selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = { if (!selected) onClick() })
                .padding(horizontal = 8.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
            content = content,
        )
    }
}

/**
 * A labelled choice row: the label on the left and a segmented control on the right,
 * stacking the control underneath when the window is narrow.
 */
@Composable
internal fun <T> SettingsSegmentedRow(
    title: String,
    description: String?,
    options: List<Pair<T, String>>,
    selected: T,
    enabled: Boolean = true,
    onSelected: (T) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth().settingsContainer()) {
        val choiceWidth = settingsChoiceMinimumWidth(options.map { it.second }) * options.size + 1.dp * (options.size - 1).coerceAtLeast(0)
        val textWidth = 240.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
        val stacked = maxWidth - 32.dp < textWidth + 16.dp + choiceWidth
        if (stacked) {
            Column(RowPadding, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SettingsRowText(title, description, enabled = enabled)
                ConnectedChoiceRow(options, selected, enabled, modifier = Modifier.fillMaxWidth(), onSelected = onSelected)
            }
        } else {
            Row(
                Modifier.heightIn(min = 60.dp).then(RowPadding),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SettingsRowText(title, description, Modifier.weight(1f), enabled)
                ConnectedChoiceRow(
                    options,
                    selected,
                    enabled,
                    modifier = Modifier.width(choiceWidth),
                    onSelected = onSelected,
                )
            }
        }
    }
}

/** A quiet "show more" control aligned with section text; the chevron shows its state. */
@Composable
internal fun SettingsDisclosure(label: String, expanded: Boolean, onToggle: () -> Unit) {
    val l10nExpanded = stringResource(Res.string.settings_expanded)
    val l10nCollapsed = stringResource(Res.string.settings_collapsed)
    val duration = if (com.lumina.ui.platform.reducedMotionRequested()) 0 else 140
    val rotation by androidx.compose.animation.core.animateFloatAsState(if (expanded) 180f else 0f, tween(duration))
    Row(
        Modifier.clip(SettingsShape).clickable(role = Role.Button, onClick = onToggle)
            .semantics { stateDescription = if (expanded) l10nExpanded else l10nCollapsed }
            .heightIn(min = 48.dp).padding(start = 2.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, letterSpacing = 0.sp),
            color = MaterialTheme.colorScheme.primary,
        )
        Icon(
            OmarchyHomeIcons.ChevronDown,
            null,
            Modifier.size(14.dp).graphicsLayer { rotationZ = rotation },
            tint = MaterialTheme.colorScheme.primary,
        )
    }
}

/**
 * A text setting as one row: the label on the left and a borderless field inline, so
 * there is no box inside the group. Narrow windows stack the field under the label.
 * [trailing] holds the row's action (Save, Remove) and only appears when it applies.
 */
@Composable
internal fun SettingsInputRow(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String = "",
    description: String? = null,
    error: String? = null,
    monospace: Boolean = true,
    password: Boolean = false,
    onSubmit: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    var focused by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    val field: @Composable (Modifier) -> Unit = { modifier ->
        androidx.compose.foundation.text.BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            visualTransformation =
            if (password) {
                androidx.compose.ui.text.input.PasswordVisualTransformation()
            } else {
                androidx.compose.ui.text.input.VisualTransformation.None
            },
            textStyle = MaterialTheme.typography.bodyMedium.copy(
                fontSize = 13.sp,
                letterSpacing = 0.sp,
                color = colors.onSurface,
                fontFamily = MaterialTheme.typography.bodyMedium.fontFamily,
            ),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(colors.primary),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Done),
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { onSubmit?.invoke() }),
            modifier = modifier
                .onFocusChanged { focused = it.isFocused }
                .semantics { contentDescription = label },
            decorationBox = { inner ->
                Box(
                    Modifier.clip(RoundedCornerShape(3.dp))
                        .background(colors.onSurface.copy(alpha = if (focused) 0.07f else 0.045f))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (value.isEmpty()) {
                        Text(
                            placeholder,
                            style = MaterialTheme.typography.bodyMedium.copy(
                                fontSize = 13.sp,
                                letterSpacing = 0.sp,
                                fontFamily = MaterialTheme.typography.bodyMedium.fontFamily,
                            ),
                            color = colors.onSurfaceVariant.copy(alpha = 0.6f),
                            maxLines = 1,
                        )
                    }
                    inner()
                }
            },
        )
    }
    val underline = when {
        error != null -> colors.error
        else -> Color.Transparent
    }
    BoxWithConstraints(Modifier.fillMaxWidth().settingsContainer()) {
        val stacked = maxWidth < 520.dp
        Column(
            Modifier.drawWithContent {
                drawContent()
                if (underline !=
                    Color.Transparent
                ) {
                    drawLine(underline, Offset(0f, size.height - 1f), Offset(size.width, size.height - 1f), 2f)
                }
            },
        ) {
            if (stacked) {
                Column(
                    Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SettingsRowText(label, description)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        field(Modifier.weight(1f).padding(vertical = 4.dp))
                        trailing?.invoke()
                    }
                }
            } else {
                Row(
                    Modifier.heightIn(min = 60.dp).padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    SettingsRowText(label, description, Modifier.widthIn(max = 200.dp).weight(0.9f))
                    field(Modifier.weight(1.4f).padding(vertical = 4.dp))
                    trailing?.invoke()
                }
            }
            if (error != null) {
                Text(
                    error,
                    Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, letterSpacing = 0.sp),
                    color = colors.error,
                )
            }
        }
    }
}

/** A text action for the end of a settings row (Save, Remove, Copy). */
@Composable
internal fun SettingsRowAction(label: String, onClick: () -> Unit, destructive: Boolean = false, enabled: Boolean = true) {
    Text(
        label,
        Modifier.clip(SettingsShape).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp).padding(horizontal = 10.dp, vertical = 9.dp),
        style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, letterSpacing = 0.sp),
        color = when {
            !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
            destructive -> MaterialTheme.colorScheme.error
            else -> MaterialTheme.colorScheme.primary
        },
    )
}

/** A dropdown setting as one row: the label on the left and the current value inline. */
@Composable
internal fun <T> SettingsDropdown(
    label: String,
    selected: T,
    options: List<Pair<T, String>>,
    shape: Shape = settingsGroupShape(index = 0, count = 1),
    onSelected: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selectedLabel = options.firstOrNull { it.first == selected }?.second.orEmpty()
    Row(
        Modifier.fillMaxWidth().settingsContainer().heightIn(min = 60.dp)
            .clickable(role = Role.DropdownList) { expanded = true }
            .padding(start = 16.dp, end = 10.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SettingsRowText(label, null, Modifier.weight(1f))
        Box {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    selectedLabel,
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp, letterSpacing = 0.sp),
                    color = MaterialTheme.colorScheme.primary,
                )
                Icon(
                    com.lumina.ui.components.home.OmarchyHomeIcons.ChevronDown,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OmarchyDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { (value, optionLabel) ->
                    OmarchyDropdownMenuItem(
                        text = {
                            Text(optionLabel, style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp, letterSpacing = 0.sp))
                        },
                        trailingIcon = if (value == selected) {
                            {
                                Icon(
                                    com.lumina.ui.components.home.OmarchyHomeIcons.Check,
                                    null,
                                    Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                        } else {
                            null
                        },
                        onClick = {
                            onSelected(value)
                            expanded = false
                        },
                    )
                }
            }
        }
    }
}

/** A labeled text field row; errors are only shown while [isError] is set. */
@Composable
internal fun SettingsTextField(
    value: String,
    label: String,
    placeholder: String = "",
    isError: Boolean = false,
    errorText: String? = null,
    reserveSupportingSpace: Boolean = false,
    shape: Shape = settingsGroupShape(index = 0, count = 1),
    onValueChange: (String) -> Unit,
) {
    SettingsInputRow(
        label = label,
        value = value,
        onValueChange = onValueChange,
        placeholder = placeholder,
        error = errorText?.takeIf { isError && it.isNotBlank() },
    )
}
