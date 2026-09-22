package com.luminaflex.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.luminaflex.ui.theme.LuminaTheme
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
class DialogLayoutIsolationTest {
    @Test
    fun nestedDialogsNeverResizeTheirCallerAndRemainWindowBounded() {
        for (connectionForm in listOf(false, true)) {
            var visible by mutableStateOf(false)
            var callerHeight = 0
            val scene = ImageComposeScene(840, 600, Density(1f)) {
                LuminaTheme {
                    Column(
                        Modifier.fillMaxWidth().onSizeChanged {
                            callerHeight = it.height
                        },
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text("Remote controls")
                        if (visible) {
                            if (connectionForm) {
                                LuminaConnectionDialog("Dialog title", { visible = false }) { Text("Dialog body") }
                            } else {
                                OmarchyAlertDialog(
                                    onDismissRequest = { visible = false },
                                    title = { Text("Dialog title") },
                                    text = { Text("Dialog body") },
                                    confirmButton = { OmarchyTextButton(onClick = { visible = false }) { Text("Done") } },
                                )
                            }
                        }
                    }
                }
            }
            fun draw() {
                Snapshot.sendApplyNotifications()
                scene.render(System.nanoTime())
            }
            fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
            try {
                draw()
                val closedHeight = callerHeight
                assertTrue(closedHeight > 0)
                visible = true
                repeat(3) { draw() }
                assertEquals(closedHeight, callerHeight, "Modal must not resize its host or add Column spacing")
                val body = scene.semanticsOwners.flatMap { descendants(it.unmergedRootSemanticsNode) }.single {
                    it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Dialog body" } == true
                }.boundsInRoot
                assertTrue(body.width > 0, "Dialog uses window bounds, not the short caller's bounds: $body")
                assertTrue(body.top >= 0 && body.bottom <= 600)
                visible = false
                repeat(3) { draw() }
                assertEquals(closedHeight, callerHeight)
            } finally {
                scene.close()
            }
        }
    }
}
