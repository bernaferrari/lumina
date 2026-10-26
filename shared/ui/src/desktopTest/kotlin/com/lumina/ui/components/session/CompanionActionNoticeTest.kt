package com.lumina.ui.components.session

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.lumina.ui.res.Res
import com.lumina.ui.res.session_dismiss_message
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class CompanionActionNoticeTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun ImageComposeScene.dismissButton() = nodes().single { node ->
        node.config.getOrNull(SemanticsActions.OnClick) != null &&
            descendants(node).any {
                l10n(Res.string.session_dismiss_message) in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
            }
    }

    @Test fun ordinaryAndErrorMessagesOfferAnAccessibleDismissAction() {
        for (failed in listOf(false, true)) {
            var dismissed = 0
            val scene = ImageComposeScene(320, 200, Density(1f)) {
                LuminaTheme { CompanionActionNotice("Couldn’t switch workspaces. Try again.", failed, { dismissed++ }) }
            }
            try {
                scene.render().close()
                val button = scene.dismissButton()
                assertTrue(button.boundsInRoot.width >= 44f)
                assertTrue(button.boundsInRoot.height >= 44f)
                button.config[SemanticsActions.OnClick].action!!.invoke()
                assertEquals(1, dismissed)
            } finally {
                scene.close()
            }
        }
    }

    @Test fun longMessagesWrapWithoutOverlappingTheDismissButton() {
        val message = "Couldn’t switch workspaces. Refresh the workspace list on the other computer, then try again."
        val scene = ImageComposeScene(280, 400, Density(1f)) {
            LuminaTheme { CompanionActionNotice(message, failed = true, onDismiss = {}) }
        }
        try {
            scene.render().close()
            val text = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.Text)?.any { value -> value.text == message } == true
            }
            val button = scene.dismissButton()
            assertTrue(text.boundsInRoot.right <= button.boundsInRoot.left)
            assertTrue(text.boundsInRoot.height > 30f, "The full message wraps into several readable lines")
        } finally {
            scene.close()
        }
    }

    @Test fun informationalProgressCanOmitTheDismissControl() {
        val scene = ImageComposeScene(320, 200, Density(1f)) {
            LuminaTheme { CompanionActionNotice("Sending…", failed = false) }
        }
        try {
            scene.render().close()
            assertTrue(scene.nodes().none { it.config.getOrNull(SemanticsActions.OnClick) != null })
        } finally {
            scene.close()
        }
    }
}
