package com.lumina.ui.platform

import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_keep_lumina_in_menu_bar
import com.lumina.ui.res.pio_keep_sharing_controls_in_menu_bar
import com.lumina.ui.res.pio_keep_sharing_controls_in_system_tray
import com.lumina.ui.res.pio_show_menu_bar_icon
import com.lumina.ui.res.pio_show_system_tray_icon
import org.jetbrains.compose.resources.StringResource

actual val supportsMenuBarIconSetting: Boolean = true

actual fun menuBarIconSettingTitle(): StringResource {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return if (os.contains("mac")) Res.string.pio_show_menu_bar_icon else Res.string.pio_show_system_tray_icon
}

actual fun menuBarIconSettingDescription(): StringResource {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return if (os.contains("mac")) {
        Res.string.pio_keep_sharing_controls_in_menu_bar
    } else {
        Res.string.pio_keep_sharing_controls_in_system_tray
    }
}

actual fun hideDockWhenBackgroundedDescription(): StringResource = Res.string.pio_keep_lumina_in_menu_bar

actual val supportsHideDockWhenBackgrounded: Boolean =
    System.getProperty("os.name").orEmpty().lowercase().contains("mac")
