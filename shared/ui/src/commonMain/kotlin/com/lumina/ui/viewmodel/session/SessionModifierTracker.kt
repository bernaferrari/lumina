package com.lumina.ui.viewmodel.session

/**
 * Tracks Shift/Ctrl/Alt/Meta so focus loss and IME sheets cannot leave a
 * stuck modifier on the host. Bit layout matches [com.lumina.engine.protocol.InputEvent.Key.modifiers].
 */
class SessionModifierTracker {
    companion object {
        const val SHIFT = 1
        const val CTRL = 2
        const val ALT = 4
        const val META = 8

        fun isModifierKey(keyCode: Int): Boolean =
            keyCode == 16 || keyCode == 17 || keyCode == 18 || keyCode in 91..93 || keyCode in 160..165

        fun bitForKey(keyCode: Int): Int = when (keyCode) {
            16, 160, 161 -> SHIFT
            17, 162, 163 -> CTRL
            18, 164, 165 -> ALT
            91, 92, 93 -> META
            else -> 0
        }
    }

    private var bits: Int = 0
    private val down = HashSet<Int>()

    val modifiers: Int get() = bits

    fun onKey(keyCode: Int, pressed: Boolean): Boolean {
        val bit = bitForKey(keyCode)
        if (bit == 0) return false
        if (pressed) {
            down.add(keyCode)
            bits = bits or bit
        } else {
            down.remove(keyCode)
            if (down.none { bitForKey(it) == bit }) {
                bits = bits and bit.inv()
            }
        }
        return true
    }

    /** Release every held modifier. Returns key codes that must be sent as up. */
    fun reset(): List<Int> {
        val released = down.toList()
        down.clear()
        bits = 0
        return released
    }

    fun isDown(keyCode: Int): Boolean = down.contains(keyCode)
}
