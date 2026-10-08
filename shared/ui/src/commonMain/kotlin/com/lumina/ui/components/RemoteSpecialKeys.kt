package com.lumina.ui.components

import androidx.compose.ui.graphics.vector.ImageVector

/**
 * Host key codes aligned with `input_injection.rs` / web `keyboard.js`.
 * [vncKeySym] overrides the code sent over VNC (X11 keysyms); when null, [resolveVncKeySym] maps it.
 */
data class RemoteSpecialKey(val label: String, val keyCode: Int, val vncKeySym: Int? = null, val icon: ImageVector? = null)

/** X11 / macOS Screen Sharing keysyms used by [com.lumina.engine.vnc.VncProtocolEngine]. */
object VncKeySym {
    const val ESCAPE = 0xFF1B
    const val TAB = 0xFF09
    const val BACKSPACE = 0xFF08
    const val RETURN = 0xFF0D
    const val SPACE = 0x0020
    const val SHIFT = 0xFFE1
    const val CONTROL = 0xFFE3
    const val ALT = 0xFFE9
    const val SUPER = 0xFFEB
    const val LEFT = 0xFF51
    const val UP = 0xFF52
    const val RIGHT = 0xFF53
    const val DOWN = 0xFF54
    const val F1 = 0xFFBE
    const val BRIGHTNESS_DOWN = 0x1008FF03
    const val BRIGHTNESS_UP = 0x1008FF02
    const val VOLUME_DOWN = 0x1008FF11
    const val VOLUME_UP = 0x1008FF13
    const val VOLUME_MUTE = 0x1008FF12
    const val MEDIA_PLAY = 0x1008FF14
    const val MEDIA_PAUSE = 0x1008FF15
    const val MEDIA_PREV = 0x1008FF16
    const val MEDIA_NEXT = 0x1008FF17
}

fun resolveVncKeySym(luminaKeyCode: Int): Int = when (luminaKeyCode) {
    8 -> VncKeySym.BACKSPACE
    9 -> VncKeySym.TAB
    13 -> VncKeySym.RETURN
    16 -> VncKeySym.SHIFT
    17 -> VncKeySym.CONTROL
    18 -> VncKeySym.ALT
    27 -> VncKeySym.ESCAPE
    32 -> VncKeySym.SPACE
    37 -> VncKeySym.LEFT
    38 -> VncKeySym.UP
    39 -> VncKeySym.RIGHT
    40 -> VncKeySym.DOWN
    91, 92, 93 -> VncKeySym.SUPER
    in 112..123 -> VncKeySym.F1 + (luminaKeyCode - 112)
    else -> luminaKeyCode
}

fun RemoteSpecialKey.resolvedKeyCode(vncSession: Boolean): Int = when {
    vncSession -> vncKeySym ?: resolveVncKeySym(keyCode)
    else -> keyCode
}

val remoteNavigationKeys =
    listOf(
        RemoteSpecialKey("Esc", 27, VncKeySym.ESCAPE),
        RemoteSpecialKey("Tab", 9, VncKeySym.TAB),
        RemoteSpecialKey("⌫", 8, VncKeySym.BACKSPACE),
        RemoteSpecialKey("↵", 13, VncKeySym.RETURN),
        RemoteSpecialKey("Space", 32, VncKeySym.SPACE),
    )

val remoteArrowKeys =
    listOf(
        RemoteSpecialKey("←", 37, VncKeySym.LEFT),
        RemoteSpecialKey("↑", 38, VncKeySym.UP),
        RemoteSpecialKey("→", 39, VncKeySym.RIGHT),
        RemoteSpecialKey("↓", 40, VncKeySym.DOWN),
    )

// Words, in the order Omarchy and the companion keyboard use: the remote is as often
// Linux or Windows as a Mac, where ⌘ and ⌥ mean nothing.
val remoteModifierKeys =
    listOf(
        RemoteSpecialKey("Ctrl", 17, VncKeySym.CONTROL),
        RemoteSpecialKey("Super", 91, VncKeySym.SUPER),
        RemoteSpecialKey("Alt", 18, VncKeySym.ALT),
        RemoteSpecialKey("Shift", 16, VncKeySym.SHIFT),
    )

val remoteFunctionKeys =
    (1..12).map { index ->
        RemoteSpecialKey(
            label = "F$index",
            keyCode = 111 + index,
            vncKeySym = VncKeySym.F1 + (index - 1),
        )
    }

/** Mac Touch Bar media / system controls (brightness, volume, playback). */
val touchBarMediaKeys =
    listOf(
        RemoteSpecialKey("Bright −", 0, VncKeySym.BRIGHTNESS_DOWN, com.lumina.ui.components.home.OmarchyHomeIcons.Dim),
        RemoteSpecialKey("Bright +", 0, VncKeySym.BRIGHTNESS_UP, com.lumina.ui.components.home.OmarchyHomeIcons.Sun),
        RemoteSpecialKey("Vol −", 0, VncKeySym.VOLUME_DOWN, com.lumina.ui.components.home.OmarchyHomeIcons.VolumeDown),
        RemoteSpecialKey("Vol +", 0, VncKeySym.VOLUME_UP, com.lumina.ui.components.home.OmarchyHomeIcons.Volume),
        RemoteSpecialKey("Mute", 0, VncKeySym.VOLUME_MUTE, com.lumina.ui.components.home.OmarchyHomeIcons.Mute),
        RemoteSpecialKey("Play", 0, VncKeySym.MEDIA_PLAY, com.lumina.ui.components.home.OmarchyHomeIcons.Play),
        RemoteSpecialKey("Pause", 0, VncKeySym.MEDIA_PAUSE, com.lumina.ui.components.home.OmarchyHomeIcons.Pause),
        RemoteSpecialKey("Prev", 0, VncKeySym.MEDIA_PREV, com.lumina.ui.components.home.OmarchyHomeIcons.SkipPrevious),
        RemoteSpecialKey("Next", 0, VncKeySym.MEDIA_NEXT, com.lumina.ui.components.home.OmarchyHomeIcons.SkipNext),
    )

/** Touch Bar function row — F1–F12 with Mac-style icons where applicable. */
val touchBarFunctionKeys =
    listOf(
        RemoteSpecialKey("F1", 112, VncKeySym.F1, com.lumina.ui.components.home.OmarchyHomeIcons.Dim),
        RemoteSpecialKey("F2", 113, VncKeySym.F1 + 1, com.lumina.ui.components.home.OmarchyHomeIcons.Sun),
        RemoteSpecialKey("F3", 114, VncKeySym.F1 + 2),
        RemoteSpecialKey("F4", 115, VncKeySym.F1 + 3),
        RemoteSpecialKey("F5", 116, VncKeySym.F1 + 4, com.lumina.ui.components.home.OmarchyHomeIcons.VolumeDown),
        RemoteSpecialKey("F6", 117, VncKeySym.F1 + 5, com.lumina.ui.components.home.OmarchyHomeIcons.Volume),
        RemoteSpecialKey("F7", 118, VncKeySym.F1 + 6, com.lumina.ui.components.home.OmarchyHomeIcons.Mute),
        RemoteSpecialKey("F8", 119, VncKeySym.F1 + 7),
        RemoteSpecialKey("F9", 120, VncKeySym.F1 + 8),
        RemoteSpecialKey("F10", 121, VncKeySym.F1 + 9),
        RemoteSpecialKey("F11", 122, VncKeySym.F1 + 10),
        RemoteSpecialKey("F12", 123, VncKeySym.F1 + 11),
    )

val touchBarEscapeKey = RemoteSpecialKey("Esc", 27, VncKeySym.ESCAPE)
