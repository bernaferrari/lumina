package com.lumina.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import com.lumina.ui.res.Res
import com.lumina.ui.res.session_arrow_down
import com.lumina.ui.res.session_arrow_left
import com.lumina.ui.res.session_arrow_right
import com.lumina.ui.res.session_arrow_up
import com.lumina.ui.res.session_backspace
import com.lumina.ui.res.session_enter
import com.lumina.ui.res.session_pause
import com.lumina.ui.res.session_play
import com.lumina.ui.res.sui_key_alt
import com.lumina.ui.res.sui_key_brightness_down
import com.lumina.ui.res.sui_key_brightness_up
import com.lumina.ui.res.sui_key_ctrl
import com.lumina.ui.res.sui_key_esc
import com.lumina.ui.res.sui_key_media_next
import com.lumina.ui.res.sui_key_media_prev
import com.lumina.ui.res.sui_key_mute
import com.lumina.ui.res.sui_key_shift
import com.lumina.ui.res.sui_key_space
import com.lumina.ui.res.sui_key_super
import com.lumina.ui.res.sui_key_tab
import com.lumina.ui.res.sui_key_volume_down
import com.lumina.ui.res.sui_key_volume_up
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/**
 * Host key codes aligned with `input_injection.rs` / web `keyboard.js`.
 * [vncKeySym] overrides the code sent over VNC (X11 keysyms); when null, [resolveVncKeySym] maps it.
 * The cap shows [labelRes] when the key has a translatable name (Esc, Ctrl, Space…), otherwise
 * [glyph] verbatim (arrows, ⌫, F-keys). Neither is ever sent to the remote computer.
 */
data class RemoteSpecialKey(
    val glyph: String,
    val keyCode: Int,
    val vncKeySym: Int? = null,
    val icon: ImageVector? = null,
    val labelRes: StringResource? = null,
    /** What a screen reader says for a key whose cap is only a symbol (⌫, ↵, arrows). */
    val spokenRes: StringResource? = null,
) {
    /** A key identified only by its code, e.g. to resolve the VNC keysym for a raw key press. */
    constructor(label: String, keyCode: Int) : this(glyph = label, keyCode = keyCode)
}

/** What the key cap shows, in the person's language. */
val RemoteSpecialKey.label: String
    @Composable get() = labelRes?.let { stringResource(it) } ?: glyph

/** The key's name for screen readers; null when the visible label already says it. */
val RemoteSpecialKey.spokenLabel: String?
    @Composable get() = spokenRes?.let { stringResource(it) }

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
    const val INSERT = 0xFF63
    const val HOME = 0xFF50
    const val END = 0xFF57
    const val PAGE_UP = 0xFF55
    const val PAGE_DOWN = 0xFF56
    const val DELETE = 0xFFFF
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
    45 -> VncKeySym.INSERT
    36 -> VncKeySym.HOME
    35 -> VncKeySym.END
    33 -> VncKeySym.PAGE_UP
    34 -> VncKeySym.PAGE_DOWN
    46 -> VncKeySym.DELETE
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
        RemoteSpecialKey("", 27, VncKeySym.ESCAPE, labelRes = Res.string.sui_key_esc),
        RemoteSpecialKey("", 9, VncKeySym.TAB, labelRes = Res.string.sui_key_tab),
        RemoteSpecialKey("⌫", 8, VncKeySym.BACKSPACE, spokenRes = Res.string.session_backspace),
        RemoteSpecialKey("↵", 13, VncKeySym.RETURN, spokenRes = Res.string.session_enter),
        RemoteSpecialKey("", 32, VncKeySym.SPACE, labelRes = Res.string.sui_key_space),
    )

val remoteArrowKeys =
    listOf(
        RemoteSpecialKey("←", 37, VncKeySym.LEFT, spokenRes = Res.string.session_arrow_left),
        RemoteSpecialKey("↑", 38, VncKeySym.UP, spokenRes = Res.string.session_arrow_up),
        RemoteSpecialKey("↓", 40, VncKeySym.DOWN, spokenRes = Res.string.session_arrow_down),
        RemoteSpecialKey("→", 39, VncKeySym.RIGHT, spokenRes = Res.string.session_arrow_right),
    )

// Words, in the order Omarchy and the companion keyboard use: the remote is as often
// Linux or Windows as a Mac, where ⌘ and ⌥ mean nothing.
val remoteModifierKeys =
    listOf(
        RemoteSpecialKey("", 17, VncKeySym.CONTROL, labelRes = Res.string.sui_key_ctrl),
        RemoteSpecialKey("", 91, VncKeySym.SUPER, labelRes = Res.string.sui_key_super),
        RemoteSpecialKey("", 18, VncKeySym.ALT, labelRes = Res.string.sui_key_alt),
        RemoteSpecialKey("", 16, VncKeySym.SHIFT, labelRes = Res.string.sui_key_shift),
    )

val remoteFunctionKeys =
    (1..12).map { index ->
        RemoteSpecialKey(
            glyph = "F$index",
            keyCode = 111 + index,
            vncKeySym = VncKeySym.F1 + (index - 1),
        )
    }

private fun mediaKey(label: StringResource, vncKeySym: Int, icon: ImageVector) =
    RemoteSpecialKey(glyph = "", keyCode = 0, vncKeySym = vncKeySym, icon = icon, labelRes = label)

/** Mac Touch Bar media / system controls (brightness, volume, playback). */
val touchBarMediaKeys =
    listOf(
        mediaKey(Res.string.sui_key_brightness_down, VncKeySym.BRIGHTNESS_DOWN, com.lumina.ui.components.home.OmarchyHomeIcons.Dim),
        mediaKey(Res.string.sui_key_brightness_up, VncKeySym.BRIGHTNESS_UP, com.lumina.ui.components.home.OmarchyHomeIcons.Sun),
        mediaKey(Res.string.sui_key_volume_down, VncKeySym.VOLUME_DOWN, com.lumina.ui.components.home.OmarchyHomeIcons.VolumeDown),
        mediaKey(Res.string.sui_key_volume_up, VncKeySym.VOLUME_UP, com.lumina.ui.components.home.OmarchyHomeIcons.Volume),
        mediaKey(Res.string.sui_key_mute, VncKeySym.VOLUME_MUTE, com.lumina.ui.components.home.OmarchyHomeIcons.Mute),
        mediaKey(Res.string.session_play, VncKeySym.MEDIA_PLAY, com.lumina.ui.components.home.OmarchyHomeIcons.Play),
        mediaKey(Res.string.session_pause, VncKeySym.MEDIA_PAUSE, com.lumina.ui.components.home.OmarchyHomeIcons.Pause),
        mediaKey(Res.string.sui_key_media_prev, VncKeySym.MEDIA_PREV, com.lumina.ui.components.home.OmarchyHomeIcons.SkipPrevious),
        mediaKey(Res.string.sui_key_media_next, VncKeySym.MEDIA_NEXT, com.lumina.ui.components.home.OmarchyHomeIcons.SkipNext),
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

val touchBarEscapeKey = RemoteSpecialKey("", 27, VncKeySym.ESCAPE, labelRes = Res.string.sui_key_esc)
