package com.lumina.ui.components.session

import com.lumina.engine.protocol.DesktopCompanionKeybind
import com.lumina.engine.sunshine.SunshineInputEvent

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

/** "Super + Shift + B", the way people read a binding. */
internal fun keybindLabel(bind: DesktopCompanionKeybind): String =
    (bind.modifiers.map { it.lowercase().replaceFirstChar(Char::uppercase) } + prettyKey(bind.key)).joinToString(" + ")

private fun prettyKey(key: String): String = when (key.lowercase()) {
    "return" -> "Enter"
    "xf86audioraisevolume" -> "Volume up"
    "xf86audiolowervolume" -> "Volume down"
    "xf86audiomute" -> "Mute"
    "xf86audioplay" -> "Play"
    "xf86audionext" -> "Next track"
    "xf86audioprev" -> "Previous track"
    "print" -> "Print Screen"
    else -> if (key.length == 1) key.uppercase() else key.lowercase().replaceFirstChar(Char::uppercase)
}
