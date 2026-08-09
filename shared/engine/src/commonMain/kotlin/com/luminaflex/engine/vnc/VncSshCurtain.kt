package com.luminaflex.engine.vnc

/** Privacy curtain for macOS VNC targets over SSH (Screens-style). */
internal object VncSshCurtain {
    const val LOCK_SCRIPT =
        """osascript -e 'tell application "System Events" to keystroke "q" using {control down, shift down}'"""

    const val DISPLAY_SLEEP_SCRIPT = "pmset displaysleepnow"

    const val RESTORE_NOTE =
        "Lumina: privacy curtain disabled — wake the remote display locally if needed."

    fun script(enabled: Boolean, displaySleep: Boolean = false): String = when {
        enabled && displaySleep -> DISPLAY_SLEEP_SCRIPT
        enabled -> LOCK_SCRIPT
        else -> "echo '$RESTORE_NOTE'"
    }
}
