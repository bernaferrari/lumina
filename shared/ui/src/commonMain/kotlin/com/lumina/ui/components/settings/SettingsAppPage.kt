package com.lumina.ui.components.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.ViewportPreset
import com.lumina.ui.components.LuminaConnectionDialog
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.platform.hideDockWhenBackgroundedDescription
import com.lumina.ui.platform.menuBarIconSettingDescription
import com.lumina.ui.platform.menuBarIconSettingTitle
import com.lumina.ui.platform.supportsHideDockWhenBackgrounded
import com.lumina.ui.platform.supportsHostNotificationSetting
import com.lumina.ui.platform.supportsMenuBarIconSetting
import com.lumina.ui.platform.supportsPhoneViewportSetting
import com.lumina.ui.res.*
import com.lumina.ui.screens.OmarchyThemePicker
import com.lumina.ui.theme.LuminaCorners
import com.lumina.ui.theme.LuminaIconSize
import com.lumina.ui.theme.isAutomaticAppearance
import com.lumina.ui.theme.luminaAccentSeed
import com.lumina.ui.theme.omarchyWebsiteTheme
import com.lumina.ui.theme.supportsDynamicAccent
import com.lumina.ui.viewmodel.HomeSettingsState
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** Appearance page: themes, accents, background behavior, and default app habits. */
@Composable
internal fun SettingsAppPage(
    settings: HomeSettingsState,
    updateSetting: ((LuminaConfig) -> LuminaConfig) -> Unit,
    showHostNotificationToggle: Boolean = supportsHostNotificationSetting,
) {
    var choosingTheme by rememberSaveable { mutableStateOf(false) }
    val themeName = omarchyWebsiteTheme(settings.accent)?.name ?: stringResource(
        if (isAutomaticAppearance(
                settings.accent,
                settings.theme,
            )
        ) {
            Res.string.aui_transport_label_auto
        } else {
            Res.string.settings_custom_appearance
        },
    )
    SettingsActionRow(
        title = stringResource(Res.string.lumina_theme),
        description = themeName,
        onClick = { choosingTheme = true },
    )
    if (choosingTheme) {
        LuminaConnectionDialog(
            title = stringResource(Res.string.screens_omarchy_themes),
            onDismiss = { choosingTheme = false },
            maxPanelWidth = 680.dp,
        ) {
            OmarchyThemePicker(
                selectedAccent = settings.accent,
                selectedMode = settings.theme,
                onSelected = { accent, mode ->
                    updateSetting { it.copy(app = it.app.copy(accent = accent, theme = mode)) }
                    choosingTheme = false
                },
            )
        }
    }
    ThemePicker(
        selected = settings.theme,
        selectedAccent = settings.accent,
        onSelected = { mode ->
            updateSetting {
                val accent = if (it.app.accent.startsWith("omarchy:")) "omarchy" else it.app.accent
                it.copy(app = it.app.copy(theme = mode, accent = accent))
            }
        },
        onAccentSelected = { accent ->
            updateSetting { it.copy(app = it.app.copy(accent = accent)) }
        },
    )
    SettingsGroup {
        SettingsToggle(
            title = stringResource(Res.string.ui_match_the_computer_s_theme_049a72),
            description = stringResource(Res.string.ui_in_a_session_with_an_omarchy_computer_lu_60e8ea),
            checked = settings.matchHostTheme,
            onCheckedChange = { enabled ->
                updateSetting { it.copy(app = it.app.copy(matchHostTheme = enabled)) }
            },
        )
    }

    SettingsToggle(
        title = stringResource(Res.string.review_reduce_motion),
        description = stringResource(Res.string.review_reduce_motion_help),
        checked = settings.reduceMotion,
        onCheckedChange = { enabled -> updateSetting { it.copy(app = it.app.copy(reduceMotion = enabled)) } },
    )

    if (supportsMenuBarIconSetting) {
        SettingsSectionHeader(
            title = stringResource(Res.string.settings_background),
            subtitle = stringResource(Res.string.ui_keep_lumina_available_without_cluttering_119f77),
        )
        SettingsGroup {
            SettingsToggle(
                title = stringResource(menuBarIconSettingTitle()),
                description = stringResource(menuBarIconSettingDescription()),
                checked = settings.menuBarIconEnabled,
                onCheckedChange = { enabled ->
                    updateSetting { it.copy(app = it.app.copy(menuBarIconEnabled = enabled)) }
                },
                shape = settingsGroupShape(index = 0, count = if (supportsHideDockWhenBackgrounded) 2 else 1),
            )
            if (supportsHideDockWhenBackgrounded) {
                SettingsToggle(
                    title = stringResource(Res.string.ui_hide_dock_icon_in_background_de48c4),
                    description = stringResource(hideDockWhenBackgroundedDescription()),
                    checked = settings.hideDockWhenBackgrounded,
                    enabled = settings.menuBarIconEnabled,
                    onCheckedChange = { enabled ->
                        updateSetting { it.copy(app = it.app.copy(hideDockWhenBackgrounded = enabled)) }
                    },
                    shape = settingsGroupShape(index = 1, count = 2),
                )
            }
        }
    }

    if (supportsPhoneViewportSetting || showHostNotificationToggle) {
        SettingsSectionHeader(
            title = stringResource(Res.string.ui_app_behavior_9301d2),
            subtitle = null,
        )
        SettingsGroup {
            if (supportsPhoneViewportSetting) {
                SettingsToggle(
                    title = stringResource(Res.string.settings_phone_viewport),
                    description = stringResource(Res.string.ui_open_sessions_in_a_compact_phone_sized_w_23770c),
                    checked = settings.phoneViewportDefault,
                    onCheckedChange = { enabled ->
                        val presetId = if (enabled) ViewportPreset.IPhone15Pro.id else ViewportPreset.Full.id
                        updateSetting { it.copy(viewer = it.viewer.copy(lastViewportPresetId = presetId)) }
                    },
                    shape = settingsGroupShape(index = 0, count = if (showHostNotificationToggle) 2 else 1),
                )
            }
            if (showHostNotificationToggle) {
                SettingsToggle(
                    title = stringResource(Res.string.settings_host_notif),
                    description = stringResource(Res.string.settings_host_notif_desc),
                    checked = settings.hostLiveNotification,
                    onCheckedChange = { enabled ->
                        updateSetting { it.copy(app = it.app.copy(hostLiveNotification = enabled)) }
                    },
                    shape = settingsGroupShape(
                        index = if (supportsPhoneViewportSetting) 1 else 0,
                        count = if (supportsPhoneViewportSetting) 2 else 1,
                    ),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ThemePicker(selected: String, selectedAccent: String, onSelected: (String) -> Unit, onAccentSelected: (String) -> Unit) {
    val l10nLight = stringResource(Res.string.settings_light)
    val l10nDark = stringResource(Res.string.settings_dark)
    val l10nAuto = stringResource(Res.string.settings_auto)
    val l10nCustomAppearance = stringResource(Res.string.settings_custom_appearance)
    val l10nChooseADisplayMode = stringResource(Res.string.settings_choose_a_display_mode_and_accent)
    val modes =
        listOf(
            Triple("light", l10nLight, com.lumina.ui.components.home.OmarchyHomeIcons.Sun),
            Triple("dark", l10nDark, com.lumina.ui.components.home.OmarchyHomeIcons.Moon),
            Triple("system", l10nAuto, com.lumina.ui.components.home.OmarchyHomeIcons.Theme),
        )
    val dynamicAccentAvailable = supportsDynamicAccent()
    val accents =
        buildList {
            if (dynamicAccentAvailable) add("dynamic")
            addAll(listOf("omarchy", "cobalt", "cyan", "teal", "green", "amber", "orange", "rose", "violet"))
        }
    val effectiveSelectedAccent = if (!dynamicAccentAvailable && selectedAccent == "dynamic") "cobalt" else selectedAccent

    SettingsSectionHeader(l10nCustomAppearance, l10nChooseADisplayMode)
    SettingsGroup {
        SettingsSegmentedRow(
            title = stringResource(Res.string.ui_display_mode_8e84f0),
            description = null,
            options = modes.map { (value, label, _) -> value to label },
            // A named Omarchy theme owns its mode, so no mode is selected while one is active.
            selected = if (selectedAccent.startsWith("omarchy:")) "theme" else selected,
            onSelected = onSelected,
        )
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SettingsRowText(stringResource(Res.string.ui_accent_233064), null)
            FlowRow(
                modifier = Modifier.fillMaxWidth().selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(0.dp),
                verticalArrangement = Arrangement.spacedBy(0.dp),
            ) {
                accents.forEach { accent ->
                    ThemeSwatch(
                        theme = accent,
                        seedColor = when (accent) {
                            "dynamic" -> null
                            "omarchy" -> com.lumina.ui.theme.defaultOmarchyWebsiteTheme(
                                dark = MaterialTheme.colorScheme.background.luminance() < 0.5f,
                            ).colorScheme().primary
                            else -> luminaAccentSeed(accent)
                        },
                        isSelected = effectiveSelectedAccent == accent,
                        dynamicColor = MaterialTheme.colorScheme.primary,
                        onClick = { onAccentSelected(accent) },
                    )
                }
            }
        }
    }
}

/** An accent's name; null for "omarchy", the brand's own, which is shown as it is. */
private fun accentLabel(accent: String): StringResource? = when (accent) {
    "dynamic" -> Res.string.aui_accent_dynamic
    "cobalt" -> Res.string.aui_accent_cobalt
    "cyan" -> Res.string.aui_accent_cyan
    "teal" -> Res.string.aui_accent_teal
    "green" -> Res.string.aui_accent_green
    "amber" -> Res.string.aui_accent_amber
    "orange" -> Res.string.aui_accent_orange
    "rose" -> Res.string.aui_accent_rose
    "violet" -> Res.string.aui_accent_violet
    else -> null
}

@Composable
private fun ThemeSwatch(theme: String, seedColor: Color?, isSelected: Boolean, dynamicColor: Color, onClick: () -> Unit) {
    val displayColor = seedColor ?: dynamicColor
    Column(
        modifier = Modifier.widthIn(min = 64.dp).clip(LuminaCorners.Pane)
            .selectable(selected = isSelected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Surface(shape = LuminaCorners.Pane, color = displayColor, modifier = Modifier.size(28.dp)) {
            Box(contentAlignment = Alignment.Center) {
                if (isSelected) {
                    Icon(
                        OmarchyHomeIcons.Check,
                        contentDescription = null,
                        tint = if (displayColor.luminance() > 0.45f) Color.Black else Color.White,
                        modifier = Modifier.size(LuminaIconSize.Small),
                    )
                }
            }
        }
        Text(
            accentLabel(theme)?.let { stringResource(it) } ?: theme.replaceFirstChar { it.uppercase() },
            style = MaterialTheme.typography.bodySmall,
            color = if (isSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
