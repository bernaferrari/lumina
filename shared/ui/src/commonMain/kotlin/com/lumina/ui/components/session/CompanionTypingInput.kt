package com.lumina.ui.components.session

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.ui.viewmodel.session.isValidSessionText

internal const val TYPING_SENTINEL = "\u200B\u200B"
internal const val TYPING_SHIFT = 16

internal fun emptyTypingField() = TextFieldValue(TYPING_SENTINEL, TextRange(TYPING_SENTINEL.length))

internal data class TypingEmission(val events: List<SunshineInputEvent>, val modifiers: Set<Int>)

internal data class TypingFieldEdit(val field: TextFieldValue, val emission: TypingEmission)

/** Composition belongs to the IME. Nothing is inserted remotely until it commits. */
internal fun typingFieldEdit(previous: TextFieldValue, next: TextFieldValue, modifiers: Set<Int>): TypingFieldEdit {
    if (next.composition != null) return TypingFieldEdit(next, TypingEmission(emptyList(), modifiers))
    if (next.text.length < TYPING_SENTINEL.length && next.text.all { it == '\u200B' }) {
        // Cancelling a composition deletes local text, not characters on the computer.
        val events = if (previous.composition != null) {
            emptyList()
        } else {
            buildList {
                repeat(TYPING_SENTINEL.length - next.text.length) { addAll(streamKeyChord(8, modifiers)) }
            }
        }
        return TypingFieldEdit(emptyTypingField(), TypingEmission(events, if (events.isEmpty()) modifiers else emptySet()))
    }
    val text = if (next.text.startsWith(TYPING_SENTINEL)) next.text.removePrefix(TYPING_SENTINEL) else next.text
    return TypingFieldEdit(emptyTypingField(), typingCommit(text, modifiers))
}

/** Both keyboards share one boundary: committed UTF-8 text, or an explicit one-shot key chord. */
internal fun typingCommit(text: String, modifiers: Set<Int>): TypingEmission {
    if (text.isEmpty()) return TypingEmission(emptyList(), modifiers)
    // Paste and IME suggestions are text segments, never a shortcut followed by text.
    val shortcut = if ((modifiers - TYPING_SHIFT).isNotEmpty() && text.length == 1) typingShortcutKey(text[0]) else null
    val events = if (shortcut != null) {
        streamKeyChord(shortcut.first, modifiers + shortcut.second)
    } else {
        val committed = if (modifiers == setOf(TYPING_SHIFT) && text.length == 1) shiftedTypingCharacter(text[0]).toString() else text
        committedTextEvents(committed)
    }
    // Even an unmappable character consumes the latch; it must never affect a later key.
    return TypingEmission(events, emptySet())
}

private fun shiftedTypingCharacter(char: Char): Char {
    val plain = "1234567890-=[]\\;',./`"
    val shifted = "!@#$%^&*()_+{}|:\"<>?~"
    return plain.indexOf(char).takeIf { it >= 0 }?.let { shifted[it] } ?: char.uppercaseChar()
}

/** Virtual keys describe physical ASCII shortcuts; ordinary text never uses this mapping. */
internal fun typingShortcutKey(char: Char): Pair<Int, Set<Int>>? {
    if (char in 'a'..'z' || char in '0'..'9') return char.uppercaseChar().code to emptySet()
    if (char in 'A'..'Z') return char.code to emptySet()
    val plain = " ;=,-./`[\\]'"
    val codes = listOf(32, 0xBA, 0xBB, 0xBC, 0xBD, 0xBE, 0xBF, 0xC0, 0xDB, 0xDC, 0xDD, 0xDE)
    plain.indexOf(char).takeIf { it >= 0 }?.let { return codes[it] to emptySet() }
    val shifted = ":+<_>?~{|}\""
    val shiftedCodes = listOf(0xBA, 0xBB, 0xBC, 0xBD, 0xBE, 0xBF, 0xC0, 0xDB, 0xDC, 0xDD, 0xDE)
    shifted.indexOf(char).takeIf { it >= 0 }?.let { return shiftedCodes[it] to setOf(TYPING_SHIFT) }
    "!@#$%^&*()".indexOf(char).takeIf { it >= 0 }?.let { return "1234567890"[it].code to setOf(TYPING_SHIFT) }
    return when (char) {
        '\n', '\r' -> 13 to emptySet()
        '\t' -> 9 to emptySet()
        else -> null
    }
}

/** Bound each UTF-8 payload without cutting a Unicode scalar or making a packet per character. */
private fun committedTextEvents(text: String): List<SunshineInputEvent> {
    val chunks = mutableListOf<String>()
    var start = 0
    var index = 0
    var bytes = 0
    while (index < text.length) {
        val char = text[index]
        val width = when {
            char.isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate() -> 2
            char.isSurrogate() || char == '\u0000' -> return emptyList()
            else -> 1
        }
        val cost = when {
            width == 2 -> 4
            char.code < 0x80 -> 1
            char.code < 0x800 -> 2
            else -> 3
        }
        if (bytes + cost > 16 * 1024) {
            chunks.add(text.substring(start, index))
            start = index
            bytes = 0
        }
        bytes += cost
        index += width
    }
    if (index > start) chunks.add(text.substring(start, index))
    return chunks.flatMap { if (isValidSessionText(it)) streamTextSubmission(it) else emptyList() }
}
