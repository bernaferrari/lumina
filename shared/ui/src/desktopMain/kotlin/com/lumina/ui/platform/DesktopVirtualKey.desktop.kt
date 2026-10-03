package com.lumina.ui.platform

import java.awt.event.KeyEvent as AwtKeyEvent

/** Translate AWT identities into the Windows virtual-key space shared by remote input routes. */
internal fun desktopVirtualKey(native: Int): Int = when (native) {
    AwtKeyEvent.VK_SHIFT -> 16
    AwtKeyEvent.VK_CONTROL -> 17
    AwtKeyEvent.VK_ALT -> 18
    AwtKeyEvent.VK_ALT_GRAPH -> 0xA5
    AwtKeyEvent.VK_META, AwtKeyEvent.VK_WINDOWS -> 0x5B
    AwtKeyEvent.VK_ENTER -> 0x0D
    AwtKeyEvent.VK_DELETE -> 0x2E
    AwtKeyEvent.VK_INSERT -> 0x2D
    AwtKeyEvent.VK_PRINTSCREEN -> 0x2C
    AwtKeyEvent.VK_CONTEXT_MENU -> 0x5D
    AwtKeyEvent.VK_KP_LEFT -> 0x25
    AwtKeyEvent.VK_KP_UP -> 0x26
    AwtKeyEvent.VK_KP_RIGHT -> 0x27
    AwtKeyEvent.VK_KP_DOWN -> 0x28
    in AwtKeyEvent.VK_F13..AwtKeyEvent.VK_F24 -> 0x7C + native - AwtKeyEvent.VK_F13
    AwtKeyEvent.VK_COMMA -> 0xBC
    AwtKeyEvent.VK_PERIOD -> 0xBE
    AwtKeyEvent.VK_MINUS -> 0xBD
    AwtKeyEvent.VK_EQUALS -> 0xBB
    AwtKeyEvent.VK_SEMICOLON -> 0xBA
    AwtKeyEvent.VK_SLASH -> 0xBF
    AwtKeyEvent.VK_BACK_QUOTE -> 0xC0
    AwtKeyEvent.VK_OPEN_BRACKET -> 0xDB
    AwtKeyEvent.VK_BACK_SLASH -> 0xDC
    AwtKeyEvent.VK_CLOSE_BRACKET -> 0xDD
    AwtKeyEvent.VK_QUOTE -> 0xDE
    else -> native.takeIf { it in 1..255 } ?: 0
}
