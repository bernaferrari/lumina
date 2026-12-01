package com.lumina.ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class SessionOverflowSwitchTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun SemanticsNode.text(value: String) = config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true

    @Test
    fun viewOnlySwitchTogglesInPlaceWithoutDismissingMenu() {
        var clicks = 0
        var dismissals = 0
        var checked by mutableStateOf(false)
        val scene = ImageComposeScene(420, 240, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                SessionToolGroupSection(
                    SessionToolGroup.Input,
                    listOf(
                        SessionOverflowAction(
                            label = "View only",
                            icon = OmarchyHomeIcons.Eye,
                            selected = checked,
                            onClick = {
                                checked = !checked
                                clicks++
                            },
                            isSwitch = true,
                        ),
                    ),
                    onDismiss = { dismissals++ },
                )
            }
        }
        try {
            repeat(4) { scene.render(System.nanoTime() + it * 16_000_000L) }
            fun row() = scene.nodes().single { node ->
                node.config.getOrNull(SemanticsProperties.Role) == Role.Switch &&
                    (node.text("View only") || descendants(node).any { it.text("View only") })
            }
            assertTrue(scene.nodes().any { it.text("View only") })
            row().config[SemanticsActions.OnClick].action!!.invoke()
            repeat(2) { scene.render(System.nanoTime() + (10 + it) * 16_000_000L) }
            row().config[SemanticsActions.OnClick].action!!.invoke()
            repeat(2) { scene.render(System.nanoTime() + (20 + it) * 16_000_000L) }
            assertEquals(2, clicks)
            assertEquals(0, dismissals)
            assertFalse(checked)
            assertTrue(scene.nodes().any { it.text("View only") })
        } finally {
            scene.close()
        }
    }
}
