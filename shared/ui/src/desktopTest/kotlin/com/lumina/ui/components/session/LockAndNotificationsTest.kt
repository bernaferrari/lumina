package com.lumina.ui.components.session

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import com.lumina.engine.protocol.DesktopCompanionNotification
import com.lumina.ui.theme.LuminaTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class LockAndNotificationsTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun ImageComposeScene.texts() = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }

    @Test fun lockScreenTypesThePasswordAndClearsIt() {
        val typed = mutableListOf<String>()
        val scene = ImageComposeScene(800, 600, Density(1f)) { LuminaTheme { CompanionLockScreen("Omarchy", onUnlock = { typed += it }) } }
        try {
            repeat(3) { scene.render(it * 16_000_000L) }
            assertTrue("Omarchy is locked" in scene.texts())
            val field = scene.nodes().first { it.config.getOrNull(SemanticsActions.SetText) != null }
            field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("hunter2"))
            scene.render(100_000_000L)
            scene.nodes().first {
                it.config.getOrNull(SemanticsActions.OnClick) != null &&
                    descendants(it).any { d -> d.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == "Unlock" } == true }
            }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.render(200_000_000L)
            assertEquals(listOf("hunter2"), typed)
            assertTrue("Unlocking…" in scene.texts())
            System.getenv("LUMINA_ONBOARDING_SCREENSHOTS")?.let {
                File(it).mkdirs()
                File(it, "lock-screen.png").writeBytes(scene.render(300_000_000L).encodeToData()!!.bytes)
            }
        } finally {
            scene.close()
        }
    }

    @Test fun lockScreenExplainsWhenItCannotType() {
        val scene = ImageComposeScene(800, 600, Density(1f)) { LuminaTheme { CompanionLockScreen("Omarchy", onUnlock = null) } }
        try {
            scene.render()
            assertTrue("Turn on screen viewing to unlock it from here." in scene.texts())
            assertTrue(scene.nodes().none { it.config.getOrNull(SemanticsActions.SetText) != null })
        } finally {
            scene.close()
        }
    }

    @Test fun onlyNewNotificationsAppear() {
        var list by mutableStateOf(listOf(DesktopCompanionNotification(1, "Mail", "Old message")))
        val scene = ImageComposeScene(800, 600, Density(1f)) { LuminaTheme { CompanionNotificationToasts(list) } }
        try {
            repeat(3) { scene.render(it * 16_000_000L) }
            assertFalse("Old message" in scene.texts(), "Notifications already there on connect are not replayed")
            list = listOf(DesktopCompanionNotification(2, "Signal", "Ana", "Lunch?")) + list
            Snapshot.sendApplyNotifications()
            repeat(20) { scene.render(100_000_000L + it * 16_000_000L) }
            assertTrue("Ana" in scene.texts())
            assertFalse("Old message" in scene.texts())
            System.getenv("LUMINA_ONBOARDING_SCREENSHOTS")?.let {
                File(it, "notification.png").writeBytes(scene.render(600_000_000L).encodeToData()!!.bytes)
            }
        } finally {
            scene.close()
        }
    }
}
