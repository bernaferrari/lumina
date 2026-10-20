package com.lumina.ui.platform

import org.jetbrains.compose.resources.StringResource

/** Where desktop users start screen sharing (menu bar vs system tray); null off the desktop. */
expect fun desktopHostEntryHint(): StringResource?
