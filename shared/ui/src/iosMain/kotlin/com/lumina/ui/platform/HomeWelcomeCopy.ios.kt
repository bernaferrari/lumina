package com.lumina.ui.platform

import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_share_this_screen
import org.jetbrains.compose.resources.StringResource

actual fun shareThisDeviceLabel(): StringResource = Res.string.pio_share_this_screen

actual val hostSharingAvailable: Boolean = false

actual val floatingAddOnCompact: Boolean = false
