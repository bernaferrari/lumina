package com.lumina.ui.components.session

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class RemoteModifierFeedbackTest {
    @Test fun everyModifierHasBalancedPressAndReleaseFeedback() {
        for ((key, modifier) in listOf(
            Key.CtrlLeft to RemoteModifier.Ctrl,
            Key.CtrlRight to RemoteModifier.Ctrl,
            Key.AltLeft to RemoteModifier.Alt,
            Key.AltRight to RemoteModifier.Alt,
            Key.ShiftLeft to RemoteModifier.Shift,
            Key.ShiftRight to RemoteModifier.Shift,
            Key.MetaLeft to RemoteModifier.Super,
            Key.MetaRight to RemoteModifier.Super,
        )) {
            assertEquals(setOf(modifier), remoteModifiersForKeyEvent(KeyEvent(key, KeyEventType.KeyDown)))
            assertTrue(remoteModifiersForKeyEvent(KeyEvent(key, KeyEventType.KeyUp)).isEmpty())
        }
    }

    @Test fun aRegularKeyRetainsEveryPhysicalModifierFlag() {
        val event = KeyEvent(
            Key.A,
            KeyEventType.KeyDown,
            isCtrlPressed = true,
            isAltPressed = true,
            isShiftPressed = true,
            isMetaPressed = true,
        )
        assertEquals(RemoteModifier.entries.toSet(), remoteModifiersForKeyEvent(event))
    }

    @Test fun badgeNamesAllHeldModifiersRatherThanOnlySuper() {
        val scene = ImageComposeScene(400, 120, Density(1f)) {
            LuminaTheme { RemoteModifierBadge(RemoteModifier.entries.toSet()) }
        }
        try {
            scene.render().close()
            fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
            val texts = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
                .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
            val expected = listOf(RemoteModifier.Ctrl, RemoteModifier.Alt, RemoteModifier.Shift, RemoteModifier.Super)
                .joinToString(" + ") { l10n(it.label) }
            assertTrue(expected in texts)
        } finally {
            scene.close()
        }
    }
}
