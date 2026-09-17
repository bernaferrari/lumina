package com.luminaflex.ui.components.session

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import com.luminaflex.engine.protocol.*
import com.luminaflex.ui.theme.LuminaTheme
import kotlin.test.*

/** Exercises hit testing through the centre button, not just the direction helper. */
@OptIn(ExperimentalComposeUiApi::class)
class CompanionRemoteGestureTest {
    @Test fun centreButtonSwipeSendsOneArrowAndTapStillSendsEnter() {
        val actions = mutableListOf<DesktopCompanionAction>()
        val snapshot = DesktopCompanionSnapshot(schema = 1, supported = true, videoEnabled = false,
            capabilities = listOf("remote_navigation"))
        val scene = ImageComposeScene(390, 844, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                CompanionRemotePad(snapshot, true, actions::add, bounded = true, onOverview = {})
            }
        }
        fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
        try {
            Snapshot.sendApplyNotifications()
            scene.render()
            val select = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
                .single { it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == "Select" } == true }
            val centre = select.boundsInRoot.center
            fun send(event: PointerEventType, point: Offset) {
                scene.sendPointerEvent(eventType = event, position = point, type = PointerType.Touch)
                scene.render()
            }
            send(PointerEventType.Press, centre)
            send(PointerEventType.Move, centre + Offset(90f, 0f))
            send(PointerEventType.Release, centre + Offset(90f, 0f))
            assertEquals(listOf(DesktopCompanionAction("remote_key", "right")), actions)
            actions.clear()
            send(PointerEventType.Press, centre)
            send(PointerEventType.Release, centre)
            assertEquals(listOf(DesktopCompanionAction("remote_key", "enter")), actions)
            actions.clear()
            send(PointerEventType.Press, centre)
            send(PointerEventType.Move, centre + Offset(500f, 0f))
            send(PointerEventType.Release, centre + Offset(500f, 0f))
            assertTrue(actions.isEmpty(), "Releasing outside cancels the gesture")
        } finally { scene.close() }
    }
    @Test fun dividerResizesPreviewAndKeepsControlsReachable() {
        val snapshot = DesktopCompanionSnapshot(schema = 1, supported = true, videoEnabled = false, capabilities = listOf("remote_navigation"))
        val scene = ImageComposeScene(390, 844, Density(1f)) {
            LuminaTheme(darkTheme = true) { CompanionRemotePad(snapshot, true, {}, bounded = true, onOverview = {}) }
        }
        fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
        fun nodes() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
        fun divider() = nodes().single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.any { text -> text.startsWith("Resize preview") } == true }
        try {
            Snapshot.sendApplyNotifications(); scene.render()
            val before = divider().boundsInRoot
            assertTrue(before.height >= 48f)
            val start = before.center
            scene.sendPointerEvent(PointerEventType.Press, start, type = PointerType.Touch)
            scene.sendPointerEvent(PointerEventType.Move, start + Offset(0f, 80f), type = PointerType.Touch)
            scene.sendPointerEvent(PointerEventType.Release, start + Offset(0f, 80f), type = PointerType.Touch)
            Snapshot.sendApplyNotifications(); scene.render()
            assertTrue(divider().boundsInRoot.top > before.top + 20f, "Dragging down gives more space to the screen")
            val select = nodes().single { it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == "Select" } == true }
            assertTrue(select.boundsInRoot.bottom < 844f)
            assertTrue(select.boundsInRoot.height >= 48f)
        } finally { scene.close() }
    }

}
