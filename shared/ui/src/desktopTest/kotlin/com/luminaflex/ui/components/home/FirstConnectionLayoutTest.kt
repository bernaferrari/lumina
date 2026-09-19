package com.luminaflex.ui.components.home

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import com.luminaflex.ui.theme.LuminaTheme
import kotlin.test.*

/** Check task access after replacing the tour, including large text and short viewports. */
@OptIn(ExperimentalComposeUiApi::class)
class FirstConnectionLayoutTest {
    private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)

    @Test
    fun welcomeKeepsAddComputerVisibleAndInvokesSetup() {
        for ((width, height, scale) in listOf(Triple(360, 640, 1f), Triple(390, 844, 1.5f), Triple(844, 390, 1.5f))) {
            var requests = 0
            val scene = ImageComposeScene(width, height, Density(1f, scale)) {
                LuminaTheme(darkTheme = true) {
                    MobileWelcome(onConnect = { requests++ }, onShare = {}, onDismiss = {})
                }
            }
            try {
                Snapshot.sendApplyNotifications()
                scene.render()
                val action = scene.semanticsOwners.flatMap { nodes(it.rootSemanticsNode) }.single {
                    it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Add computer" } == true &&
                        it.config.getOrNull(SemanticsActions.OnClick) != null
                }
                assertTrue(action.boundsInRoot.height >= 48f, "Primary action must remain touchable")
                assertTrue(action.boundsInRoot.top >= 0f && action.boundsInRoot.bottom <= height, "Setup must stay visible")
                assertTrue(action.boundsInRoot.left >= 0f && action.boundsInRoot.right <= width, "No horizontal clipping")
                action.config[SemanticsActions.OnClick].action!!.invoke()
                assertEquals(1, requests)
            } finally {
                scene.close()
            }
        }
    }
}
