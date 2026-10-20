package com.lumina.ui.components.session

import androidx.compose.runtime.Composable
import com.lumina.engine.protocol.DesktopCompanionKeybind
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.ui.res.Res
import com.lumina.ui.res.sui_hypr_key_enter
import com.lumina.ui.res.sui_hypr_key_mute
import com.lumina.ui.res.sui_hypr_key_next_track
import com.lumina.ui.res.sui_hypr_key_play
import com.lumina.ui.res.sui_hypr_key_previous_track
import com.lumina.ui.res.sui_hypr_key_print_screen
import com.lumina.ui.res.sui_hypr_key_volume_down
import com.lumina.ui.res.sui_hypr_key_volume_up
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/**
 * The virtual-key code the stream expects for a key name as Hyprland reports it
 * (`RETURN`, `b`, `F5`, `XF86AudioRaiseVolume`), or null for keys it can't press.
 */
internal fun hyprlandKeyCode(name: String): Int? {
    val key = name.trim()
    if (key.length == 1) {
        val c = key[0].uppercaseChar()
        if (c in 'A'..'Z' || c in '0'..'9') return c.code
    }
    Regex("^[Ff](\\d{1,2})$").matchEntire(key)?.groupValues?.get(1)?.toInt()?.takeIf { it in 1..24 }?.let { return 0x6F + it }
    return when (key.lowercase()) {
        "return", "enter", "kp_enter" -> 0x0D
        "space" -> 0x20
        "escape" -> 0x1B
        "tab" -> 0x09
        "backspace" -> 0x08
        "delete" -> 0x2E
        "insert" -> 0x2D
        "home" -> 0x24
        "end" -> 0x23
        "prior", "page_up" -> 0x21
        "next", "page_down" -> 0x22
        "left" -> 0x25
        "up" -> 0x26
        "right" -> 0x27
        "down" -> 0x28
        "print" -> 0x2C
        "comma" -> 0xBC
        "period" -> 0xBE
        "minus" -> 0xBD
        "equal" -> 0xBB
        "slash" -> 0xBF
        "backslash" -> 0xDC
        "semicolon" -> 0xBA
        "apostrophe" -> 0xDE
        "grave" -> 0xC0
        "bracketleft" -> 0xDB
        "bracketright" -> 0xDD
        "xf86audioraisevolume" -> 0xAF
        "xf86audiolowervolume" -> 0xAE
        "xf86audiomute" -> 0xAD
        "xf86audioplay", "xf86audiopause" -> 0xB3
        "xf86audionext" -> 0xB0
        "xf86audioprev" -> 0xB1
        else -> null
    }
}

private val modifierCodes = mapOf("SUPER" to 0x5B, "CTRL" to 0xA2, "ALT" to 0xA4, "SHIFT" to 0xA0)

/** The key presses that trigger [bind] on the host, or null when a key can't be sent. */
internal fun keybindChord(bind: DesktopCompanionKeybind): List<SunshineInputEvent>? {
    val code = hyprlandKeyCode(bind.key) ?: return null
    val modifiers = bind.modifiers.map { modifierCodes[it.uppercase()] ?: return null }
    return streamKeyChord(code, modifiers.toCollection(LinkedHashSet()))
}

/** Readable names for the xkb key names a host binding uses; the xkb names themselves are wire values. */
internal val hyprlandKeyNames: Map<String, StringResource> = mapOf(
    "return" to Res.string.sui_hypr_key_enter,
    "xf86audioraisevolume" to Res.string.sui_hypr_key_volume_up,
    "xf86audiolowervolume" to Res.string.sui_hypr_key_volume_down,
    "xf86audiomute" to Res.string.sui_hypr_key_mute,
    "xf86audioplay" to Res.string.sui_hypr_key_play,
    "xf86audionext" to Res.string.sui_hypr_key_next_track,
    "xf86audioprev" to Res.string.sui_hypr_key_previous_track,
    "print" to Res.string.sui_hypr_key_print_screen,
)

/** [hyprlandKeyNames] resolved for the current locale, for [keybindLabel]. */
@Composable
internal fun rememberHyprlandKeyNames(): Map<String, String> = hyprlandKeyNames.mapValues { stringResource(it.value) }

/** "Super + Shift + B", the way people read a binding. [keyNames] comes from [rememberHyprlandKeyNames]. */
internal fun keybindLabel(bind: DesktopCompanionKeybind, keyNames: Map<String, String>): String =
    (bind.modifiers.map { it.lowercase().replaceFirstChar(Char::uppercase) } + prettyKey(bind.key, keyNames)).joinToString(" + ")

private fun prettyKey(key: String, keyNames: Map<String, String>): String = keyNames[key.lowercase()]
    ?: if (key.length == 1) key.uppercase() else key.lowercase().replaceFirstChar(Char::uppercase)
