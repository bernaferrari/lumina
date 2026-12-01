package com.lumina.ui.components.settings

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.lumina.ui.res.Res
import com.lumina.ui.res.remove
import com.lumina.ui.res.common_save
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.theme.omarchyWebsiteThemes
import java.io.File
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
class ConnectionServerSettingsTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    @Test fun serverChangesRequireExplicitSaveAndOnlyPersistedValueShowsSaved() {
        for (width in listOf(390, 1100)) {
            var address by mutableStateOf("")
            var savedAddress by mutableStateOf("")
            val saveRequests = mutableListOf<String>()
            var removals = 0
            val scene = ImageComposeScene(width, 600, Density(1f)) {
                LuminaTheme(colorSchemeOverride = omarchyWebsiteThemes.single { it.id == "gruvbox" }.colorScheme()) {
                    Surface(Modifier.fillMaxSize()) {
                        Box(Modifier.padding(24.dp)) {
                            Column(Modifier.widthIn(max = 520.dp).fillMaxWidth()) {
                                ConnectionServerSettings(address, savedAddress, {
                                    address = it
                                }, { saveRequests.add(address) }, { removals++ })
                            }
                        }
                    }
                }
            }
            fun draw() {
                Snapshot.sendApplyNotifications()
                scene.render(System.nanoTime())
            }
            fun nodes() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
            fun field() = nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
            fun button(label: String) = nodes().first { node ->
                node.config.getOrNull(SemanticsActions.OnClick) != null &&
                    descendants(node).any {
                        it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true
                    }
            }
            fun input(value: String) {
                field().config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))
                draw()
            }
            try {
                draw()
                fun hasAction(label: String) = nodes().any { node ->
                    node.config.getOrNull(SemanticsActions.OnClick) != null &&
                        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
                }
                assertFalse(hasAction("Save"), "Nothing to save yet")
                input("not an address")
                assertFalse(hasAction("Save"), "An invalid address cannot be saved")
                assertTrue(
                    nodes().any {
                        it.config.getOrNull(SemanticsProperties.Text)?.any { t ->
                            t.text ==
                                "Enter an http:// or https:// address."
                        } ==
                            true
                    },
                )
                field().config[SemanticsActions.OnImeAction].action!!.invoke()
                assertTrue(saveRequests.isEmpty())
                input("https://relay.example.com")
                assertTrue(saveRequests.isEmpty(), "Typing must not save configuration")
                assertEquals("", savedAddress)
                button(l10n(Res.string.common_save)).config[SemanticsActions.OnClick].action!!.invoke()
                draw()
                assertEquals(listOf("https://relay.example.com"), saveRequests)
                assertTrue(hasAction("Save"), "Do not claim saved until persistence reports the new value")
                savedAddress = "https://relay.example.com"
                draw()
                assertFalse(hasAction("Save"))
                input("https://relay.example.com/")
                assertFalse(hasAction("Save"), "A trailing slash must not create an unsaved change")
                assertTrue(button(l10n(Res.string.remove)).boundsInRoot.right <= width)
                System.getenv("LUMINA_ONBOARDING_SCREENSHOTS")?.let { path ->
                    File(path).mkdirs()
                    File(path, "gruvbox-connection-server-$width.png").writeBytes(scene.render(System.nanoTime()).encodeToData()!!.bytes)
                }
                button(l10n(Res.string.remove)).config[SemanticsActions.OnClick].action!!.invoke()
                assertEquals(1, removals)
                input("https://")
                assertFalse(hasAction("Remove"), "An invalid edit must not offer to delete the saved server")
                button("Revert").config[SemanticsActions.OnClick].action!!.invoke()
                draw()
                assertEquals(savedAddress, address)
                input("")
                assertTrue(hasAction("Remove"), "Clearing the field still offers explicit removal")
                input("https://another.example.com")
                field().config[SemanticsActions.OnImeAction].action!!.invoke()
                assertEquals(listOf("https://relay.example.com", "https://another.example.com"), saveRequests)
            } finally {
                scene.close()
            }
        }
    }
}
