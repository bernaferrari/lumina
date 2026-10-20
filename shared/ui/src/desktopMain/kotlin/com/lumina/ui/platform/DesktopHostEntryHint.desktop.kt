package com.lumina.ui.platform

import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_share_from_menu_bar_icon
import com.lumina.ui.res.pio_share_from_system_tray_icon
import org.jetbrains.compose.resources.StringResource

actual fun desktopHostEntryHint(): StringResource? {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return if (os.contains("mac")) {
        Res.string.pio_share_from_menu_bar_icon
    } else {
        Res.string.pio_share_from_system_tray_icon
    }
}
