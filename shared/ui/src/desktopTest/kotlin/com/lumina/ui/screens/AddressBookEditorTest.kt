package com.lumina.ui.screens

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import com.lumina.domain.model.Platform
import com.lumina.ui.res.Res
import com.lumina.ui.res.ab_device_id
import com.lumina.ui.res.common_save
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import java.io.File
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
class AddressBookEditorTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun ImageComposeScene.draw() {
        Snapshot.sendApplyNotifications()
        render(System.nanoTime())
    }

    @Test fun boundedEditorKeepsSaveVisibleAndPreservesEditableValues() {
        for ((width, height, scale) in listOf(Triple(1280, 800, 1f), Triple(390, 640, 1.5f), Triple(844, 390, 1.5f))) {
            var saved: List<Any?>? = null
            val scene = ImageComposeScene(width, height, Density(1f, scale)) {
                LuminaTheme {
                    AddressBookEntryDialog(
                        "host-123",
                        "Studio",
                        Platform.LINUX,
                        "Desk",
                        {},
                        { name, platform, notes -> saved = listOf(name, platform, notes) },
                    )
                }
            }
            try {
                scene.draw()
                assertFalse(
                    scene.nodes().any {
                        it.config.getOrNull(SemanticsProperties.Text)?.any { text ->
                            text.text ==
                                "Automatic follows the Lumina theme."
                        } ==
                            true
                    },
                )
                val fields = scene.nodes().filter { it.config.getOrNull(SemanticsActions.SetText) != null }
                assertEquals(2, fields.size, "Only name and notes are editable when editing an existing computer")
                val deviceId = scene.nodes().single {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.ab_device_id)) == true
                }
                assertTrue(deviceId.config.contains(SemanticsProperties.Disabled))
                assertNull(deviceId.config.getOrNull(SemanticsActions.SetText))
                val nameField = fields.single {
                    it.config.getOrNull(SemanticsProperties.EditableText)?.text == "Studio"
                }
                nameField.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("  Workstation  "))
                scene.draw()
                val save = scene.nodes().first {
                    it.config.getOrNull(SemanticsActions.OnClick) != null &&
                        descendants(it).any { child ->
                            child.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == l10n(Res.string.common_save) } ==
                                true
                        }
                }
                assertTrue(save.boundsInRoot.height >= 48f)
                assertTrue(save.boundsInRoot.bottom <= height)
                assertTrue(scene.nodes().any { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null })
                System.getenv("LUMINA_ONBOARDING_SCREENSHOTS")?.let { path ->
                    File(path).mkdirs()
                    File(path, "address-book-$width-$height.png").writeBytes(scene.render(System.nanoTime()).encodeToData()!!.bytes)
                }
                save.config[SemanticsActions.OnClick].action!!.invoke()
                assertEquals(listOf("Workstation", Platform.LINUX, "Desk"), saved)
            } finally {
                scene.close()
            }
        }
    }
}
