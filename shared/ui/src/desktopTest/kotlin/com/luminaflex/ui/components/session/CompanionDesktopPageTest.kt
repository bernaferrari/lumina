package com.luminaflex.ui.components.session

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.luminaflex.engine.protocol.*
import com.luminaflex.ui.theme.LuminaTheme
import java.io.File
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
class CompanionDesktopPageTest {
    @Test fun windowListFocusesCorrectWindowAndKeepsLayoutOptional() {
        val snapshot = DesktopCompanionSnapshot(schema = 1, supported = true, videoEnabled = false,
            workspaces = listOf(DesktopCompanionWorkspace(1, "1", true, 3), DesktopCompanionWorkspace(2, "Code", false, 0)),
            windows = listOf(
                DesktopCompanionWindow("0x1", "Daily notes", "Obsidian", 1, focused = true),
                DesktopCompanionWindow("0x2", "Omarchy — Documentation", "Chromium", 1, focused = false),
                DesktopCompanionWindow("0x3", "~/projects/lumina", "Terminal", 1, focused = false)),
            capabilities = listOf("move_window_to_workspace"))
        for ((width, height) in listOf(390 to 844, 844 to 390)) {
            val actions = mutableListOf<DesktopCompanionAction>()
            val scene = ImageComposeScene(width, height, Density(1f)) {
                LuminaTheme(darkTheme = true, dynamicColor = false) {
                    Surface { Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                        CompanionDesktopPage(snapshot, true, actions::add)
                    } }
                }
            }
            fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
            fun nodes() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
            try {
                Snapshot.sendApplyNotifications()
                val image = scene.render()
                val file = File("build/outputs/desktop-redesign/$width.png")
                file.parentFile.mkdirs(); file.writeBytes(image.encodeToData()!!.bytes)
                assertFalse(nodes().any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.any { text -> text.startsWith("Workspace layout") } == true })
                val browser = nodes().single { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Chromium" } == true && it.config.getOrNull(SemanticsActions.OnClick) != null }
                assertTrue(browser.boundsInRoot.height >= 48f)
                assertTrue(browser.config[SemanticsActions.OnClick].action!!.invoke())
                assertEquals(listOf(DesktopCompanionAction("focus_window", "0x2")), actions)
                val options = nodes().single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Actions for Chromium") == true && it.config.getOrNull(SemanticsActions.OnClick) != null }
                assertTrue(options.config[SemanticsActions.OnClick].action!!.invoke())
                Snapshot.sendApplyNotifications(); scene.render()
                val move = nodes().single { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Move to 2 · Code" } == true && it.config.getOrNull(SemanticsActions.OnClick) != null }
                assertTrue(move.config[SemanticsActions.OnClick].action!!.invoke())
                assertEquals(companionMoveAction(snapshot, true, "0x2", 2), actions.last())
                assertEquals(2, actions.size, "Opening window options must not focus its parent row")
            } finally { scene.close() }
        }
    }
}
