package com.luminaflex.ui.viewmodel.session

/**
 * Viewer-side key repeat: first event is the physical down, later ticks are
 * repeats until [onRelease] or [reset]. Pure so unit tests can drive [nowMs].
 */
class SessionKeyRepeat(
    val initialDelayMs: Long = 400L,
    val intervalMs: Long = 33L,
) {
    data class HeldKey(val keyCode: Int, val modifiers: Int, val downAtMs: Long, var nextRepeatAtMs: Long)

    private val held = LinkedHashMap<Int, HeldKey>()

    fun onPress(keyCode: Int, modifiers: Int, nowMs: Long): Boolean {
        if (keyCode == 0 || held.containsKey(keyCode)) return false
        held[keyCode] = HeldKey(keyCode, modifiers, nowMs, nowMs + initialDelayMs)
        return true
    }

    fun onRelease(keyCode: Int): HeldKey? = held.remove(keyCode)

    fun poll(nowMs: Long): List<HeldKey> {
        if (held.isEmpty()) return emptyList()
        val due = ArrayList<HeldKey>()
        held.values.forEach { key ->
            if (nowMs >= key.nextRepeatAtMs) {
                due.add(key)
                key.nextRepeatAtMs = nowMs + intervalMs
            }
        }
        return due
    }

    fun reset(): List<HeldKey> {
        val released = held.values.toList()
        held.clear()
        return released
    }

    fun isHeld(keyCode: Int): Boolean = held.containsKey(keyCode)

    fun heldModifiers(): Int = held.values.fold(0) { acc, key -> acc or key.modifiers }

    val heldKeyCodes: Set<Int> get() = held.keys.toSet()
}
