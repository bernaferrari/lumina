package com.lumina.ui.platform

import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_keep_lumina_in_menu_bar
import com.lumina.ui.res.pio_keep_sharing_controls_in_system_tray
import com.lumina.ui.res.pio_show_system_tray_icon
import org.jetbrains.compose.resources.StringResource

actual val supportsMenuBarIconSetting: Boolean = false

// Never shown: this platform has no menu bar icon setting.
actual fun menuBarIconSettingTitle(): StringResource = Res.string.pio_show_system_tray_icon

actual fun menuBarIconSettingDescription(): StringResource = Res.string.pio_keep_sharing_controls_in_system_tray

actual fun hideDockWhenBackgroundedDescription(): StringResource = Res.string.pio_keep_lumina_in_menu_bar

actual val supportsHideDockWhenBackgrounded: Boolean = false
