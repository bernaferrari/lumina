package com.lumina.ui.components.session

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.lumina.engine.protocol.*
import com.lumina.ui.res.Res
import com.lumina.ui.res.ui_window_carousel_swipe_to_switch_windows_23373d
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import java.io.File
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
class CompanionDesktopPageTest {
    @Test fun flingUpdatesStoryAndFocusesOnlyAfterSettling() {
        for (enabled in listOf(true, false)) {
            for ((width, height) in listOf(390 to 844, 844 to 390)) {
                val actions = mutableListOf<DesktopCompanionAction>()
                val snapshot = DesktopCompanionSnapshot(
                    schema = 1,
                    supported = true,
                    videoEnabled = false,
                    workspaces = listOf(DesktopCompanionWorkspace(1, "1", true, 3)),
                    windows = listOf(
                        DesktopCompanionWindow("0x1", "Daily notes", "Obsidian", 1, focused = true),
                        DesktopCompanionWindow("0x2", "Omarchy — Documentation", "Chromium", 1, focused = false),
                        DesktopCompanionWindow("0x3", "~/projects/lumina", "Terminal", 1, focused = false),
                    ),
                )
                val scene = ImageComposeScene(width, height, Density(1f)) {
                    LuminaTheme(darkTheme = true, dynamicColor = false) {
                        Surface { CompanionDesktopPage(snapshot, enabled, actions::add, modifier = Modifier.fillMaxSize().padding(16.dp)) }
                    }
                }
                fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
                fun nodes() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
                fun render() {
                    Snapshot.sendApplyNotifications()
                    scene.render()
                }
                try {
                    render()
                    assertTrue(actions.isEmpty(), "Opening the page must not change host focus")
                    val carousel = nodes().single {
                        it.config.getOrNull(
                            SemanticsProperties.ContentDescription,
                        )?.contains(l10n(Res.string.ui_window_carousel_swipe_to_switch_windows_23373d)) ==
                            true
                    }
                    val bounds = carousel.boundsInRoot
                    assertTrue(bounds.height <= 110f && bounds.bottom <= height)
                    val start = Offset(bounds.center.x + 65f, bounds.center.y)
                    scene.sendPointerEvent(
                        PointerEventType.Press,
                        start,
                        type = PointerType.Touch,
                        timeMillis = 100,
                    )
                    scene.sendPointerEvent(PointerEventType.Move, start - Offset(35f, 0f), type = PointerType.Touch, timeMillis = 140)
                    render()
                    scene.sendPointerEvent(PointerEventType.Move, start - Offset(110f, 0f), type = PointerType.Touch, timeMillis = 180)
                    render()
                    assertTrue(actions.isEmpty(), "Dragging must not spam host focus")
                    scene.sendPointerEvent(PointerEventType.Release, start - Offset(110f, 0f), type = PointerType.Touch, timeMillis = 190)
                    repeat(100) {
                        render()
                        Thread.sleep(10)
                    }
                    val selected = nodes().single {
                        it.config.getOrNull(SemanticsProperties.Selected) == true &&
                            it.config.getOrNull(SemanticsProperties.ContentDescription)?.any { text -> text.startsWith("Show ") } == true
                    }
                    val description = selected.config[SemanticsProperties.ContentDescription].first()
                    val target = snapshot.windows.single { description == "Show ${it.app}: ${it.title}" }
                    assertNotEquals("0x1", target.address)
                    assertTrue(
                        nodes().any {
                            it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == target.title } == true
                        },
                        "Upper story follows the carousel",
                    )
                    if (enabled) {
                        assertEquals(listOf(DesktopCompanionAction("focus_window", target.address)), actions)
                    } else {
                        assertTrue(actions.isEmpty(), "View-only browsing must never control the host")
                    }
                    val image = scene.render()
                    val file = File("build/outputs/window-stories/$width.png")
                    file.parentFile.mkdirs()
                    file.writeBytes(image.encodeToData()!!.bytes)
                } finally {
                    scene.close()
                }
            }
        }
    }
}
