package com.lumina.ui.components.session

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.lumina.engine.sunshine.SunshineInputEvent
import kotlin.test.*

class CompanionTypingInputTest {
    private fun edited(text: String, composition: TextRange? = null) =
        TextFieldValue(TYPING_SENTINEL + text, TextRange(TYPING_SENTINEL.length + text.length), composition)

    @Test fun committedUnicodeAndMultilinePasteRemainIntact() {
        for (text in listOf("ação", "Olá 😀", "👩🏽‍💻", "e\u0301", "first\nsecond\tthird", "a\u200Bb")) {
            val result = typingFieldEdit(emptyTypingField(), edited(text), emptySet())
            assertEquals(listOf(SunshineInputEvent.Text(text)), result.emission.events)
            assertEquals(emptyTypingField(), result.field)
        }
    }

    @Test fun composingTextIsReplaceableAndOnlyFinalTextReachesTheComputer() {
        val first = typingFieldEdit(emptyTypingField(), edited("ac", TextRange(2, 4)), setOf(17))
        assertTrue(first.emission.events.isEmpty())
        assertEquals(setOf(17), first.emission.modifiers)
        val replacement = typingFieldEdit(first.field, edited("ação", TextRange(2, 6)), emptySet())
        assertTrue(replacement.emission.events.isEmpty())
        assertEquals("ação", replacement.field.text.removePrefix(TYPING_SENTINEL))
        val final = typingFieldEdit(replacement.field, edited("ação"), emptySet())
        assertEquals(listOf(SunshineInputEvent.Text("ação")), final.emission.events)
        assertEquals(emptyTypingField(), final.field)
    }

    @Test fun compositionCancellationAndDeletionNeverDeleteRemoteText() {
        val composing = edited("abc", TextRange(2, 5))
        val shortened = typingFieldEdit(composing, edited("a", TextRange(2, 3)), emptySet())
        assertTrue(shortened.emission.events.isEmpty())
        val cancelled = typingFieldEdit(shortened.field, emptyTypingField(), emptySet())
        assertTrue(cancelled.emission.events.isEmpty())
        assertEquals(emptyTypingField(), cancelled.field)
    }

    @Test fun backspaceAfterCommitIsAnExplicitReleasedKey() {
        val backspace = typingFieldEdit(emptyTypingField(), TextFieldValue("\u200B"), setOf(17))
        assertEquals(streamKeyChord(8, setOf(17)), backspace.emission.events)
        assertTrue(backspace.emission.modifiers.isEmpty())
    }

    @Test fun bothKeyboardModesInterpretShiftedShortcutsAndSpaceEqually() {
        for (letter in listOf('C', 'V')) {
            val phone = typingFieldEdit(emptyTypingField(), edited(letter.toString()), setOf(17, TYPING_SHIFT)).emission
            val custom = typingCommit(letter.toString(), setOf(17, TYPING_SHIFT))
            assertEquals(streamKeyChord(letter.code, setOf(17, TYPING_SHIFT)), phone.events)
            assertEquals(phone.events, custom.events)
            assertTrue(custom.modifiers.isEmpty())
        }
        val space = typingFieldEdit(emptyTypingField(), edited(" "), setOf(91)).emission
        assertEquals(streamKeyChord(32, setOf(91)), space.events)
        assertTrue(space.modifiers.isEmpty())
        assertEquals(space.events, typingCommit(" ", setOf(91)).events)
        assertEquals(listOf(SunshineInputEvent.Text("x")), typingCommit("x", space.modifiers).events)
    }

    @Test fun pasteAndSuggestionsAreTextEvenIfAModifierWasLatched() {
        for (text in listOf("Olá 😀", "two\nlines", "suggestion")) {
            assertEquals(listOf(SunshineInputEvent.Text(text)), typingCommit(text, setOf(17)).events)
            assertTrue(typingCommit(text, setOf(17)).modifiers.isEmpty())
        }
    }

    @Test fun explicitShortcutsCoverDigitsPunctuationTabEnterAndArrowSelection() {
        for ((text, code) in listOf("1" to 49, "," to 0xBC, "." to 0xBE, "\t" to 9, "\n" to 13)) {
            assertEquals(streamKeyChord(code, setOf(91)), typingCommit(text, setOf(91)).events)
        }
        assertEquals(streamKeyChord(49, setOf(17, 16)), typingCommit("!", setOf(17)).events)
        assertEquals(
            listOf(
                SunshineInputEvent.Key(16, true),
                SunshineInputEvent.Key(37, true),
                SunshineInputEvent.Key(37, false),
                SunshineInputEvent.Key(16, false),
            ),
            streamKeyChord(37, setOf(16)),
        )
        assertEquals(streamKeyChord(67, setOf(17)), typingCommit("c", setOf(17)).events)
        assertEquals(streamKeyChord(67, setOf(17)), typingCommit("C", setOf(17)).events)
        assertEquals(listOf(SunshineInputEvent.Text("C")), typingCommit("c", setOf(16)).events)
    }

    @Test fun largePasteUsesBoundedUtf8PayloadsWithoutLosingCharacters() {
        val text = "a".repeat(16 * 1024 - 1) + "😀ação".repeat(4000)
        val events = typingCommit(text, emptySet()).events.map { (it as SunshineInputEvent.Text).text }
        assertTrue(events.size > 1)
        assertEquals(text, events.joinToString(""))
        assertTrue(events.all { it.encodeToByteArray().size <= 16 * 1024 })
        assertTrue(events.all { !it.first().isLowSurrogate() && !it.last().isHighSurrogate() })
    }

    @Test fun unsupportedModifierTextConsumesItsLatchAndInvalidTextIsNotSent() {
        assertTrue(typingCommit("😀", setOf(91)).modifiers.isEmpty())
        assertEquals(listOf(SunshineInputEvent.Text("😀")), typingCommit("😀", setOf(91)).events)
        assertTrue(typingCommit("\uD83D", emptySet()).events.isEmpty())
        assertTrue(typingCommit("before\u0000after", emptySet()).events.isEmpty())
    }
}
