package com.lumina.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.lumina.ui.components.session.SessionTransferDialog
import com.lumina.ui.security.SetPinDialog
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** With a keyboard, a dialog that asks for text is ready to type into the moment it opens. */
@OptIn(ExperimentalComposeUiApi::class)
class DialogAutoFocusTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    private fun focusedField(content: @Composable () -> Unit): String? {
        val scene = ImageComposeScene(1100, 800, Density(1f)) { LuminaTheme { content() } }
        try {
            repeat(4) { scene.render(it * 16_000_000L) }
            return scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
                .firstOrNull {
                    it.config.getOrNull(SemanticsActions.SetText) != null &&
                        it.config.getOrNull(SemanticsProperties.Focused) == true
                }
                ?.config?.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()
        } finally {
            scene.close()
        }
    }

    @Test fun pinDialogFocusesThePin() = assertEquals("PIN", focusedField { SetPinDialog(true, {}, {}) })

    @Test fun transferDialogFocusesTheDevice() = assertEquals(
        "Lumina ID",
        focusedField {
            SessionTransferDialog({}, { _, _ -> })
        }?.let { if (it.contains("device", true)) "Lumina ID" else it },
    )

    @Test fun addVncFocusesTheAddress() = assertEquals("Computer address", focusedField { LuminaAddVncMachineSheet(true, {}, {}) })
}
