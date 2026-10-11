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
        val scene = ImageComposeScene(800, 600, Density(1f)) {
            LuminaTheme { CompanionLockScreen("Omarchy", onUnlock = { typed += it }, allowPasswordEntry = true) }
        }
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

    @Test fun lockScreenHidesThePasswordFieldUnlessTheLabFlagIsOn() {
        val typed = mutableListOf<String>()
        val scene = ImageComposeScene(800, 600, Density(1f)) {
            LuminaTheme { CompanionLockScreen("Omarchy", onUnlock = { typed += it }) }
        }
        try {
            scene.render()
            assertTrue("Omarchy is locked" in scene.texts())
            // The honest locked state stays; typing moves to the streamed screen.
            assertTrue("Type your password on the stream keyboard to unlock." in scene.texts())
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

    @Test fun notificationsStayQuietUntilTheInboxIsOpened() {
        var banners by mutableStateOf(false)
        val scene = ImageComposeScene(800, 600, Density(1f)) {
            LuminaTheme {
                CompanionNotifications(
                    notifications = listOf(DesktopCompanionNotification(1, "Signal", "Ana", "Lunch?")),
                    available = true,
                    bannersEnabled = banners,
                    onBannersEnabledChange = { banners = it },
                )
            }
        }
        try {
            repeat(3) { scene.render(it * 16_000_000L) }
            assertTrue(scene.nodes().any { it.config.getOrNull(SemanticsActions.OnClick) != null }, "The quiet indicator is offered")
            assertFalse("Lunch?" in scene.texts(), "Bodies stay out of sight without consent")
            scene.nodes().first { it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            repeat(10) { scene.render(100_000_000L + it * 64_000_000L) }
            assertTrue("Lunch?" in scene.texts(), "The inbox lists the host’s notifications")
            assertTrue("Pop up new ones" in scene.texts(), "The one consent toggle lives in the inbox")
        } finally {
            scene.close()
        }
    }

    @Test fun emptyNotificationsAreValidAndOutagesAreDistinct() {
        // Consent on: an empty inbox is honestly empty.
        val quiet = ImageComposeScene(800, 600, Density(1f)) {
            LuminaTheme {
                CompanionNotifications(
                    emptyList(),
                    available = true,
                    bannersEnabled = false,
                    onBannersEnabledChange = {},
                    contentEnabled = true,
                )
            }
        }
        try {
            quiet.render()
            quiet.nodes().first { it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            repeat(4) { quiet.render(16_000_000L + it * 64_000_000L) }
            assertTrue("No notifications" in quiet.texts())
            assertFalse("couldn’t be read" in quiet.texts())
        } finally {
            quiet.close()
        }
        val outage = ImageComposeScene(800, 600, Density(1f)) {
            LuminaTheme {
                CompanionNotifications(
                    emptyList(),
                    available = false,
                    bannersEnabled = false,
                    onBannersEnabledChange = {},
                    contentEnabled = true,
                )
            }
        }
        try {
            outage.render()
            assertTrue("Unavailable" in outage.texts(), "The indicator shows the provider state")
            outage.nodes().first { it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            repeat(4) { outage.render(16_000_000L + it * 64_000_000L) }
            assertTrue("The computer’s notifications couldn’t be read." in outage.texts())
            assertFalse("No notifications" in outage.texts(), "An outage is not an empty inbox")
        } finally {
            outage.close()
        }
    }

    @Test fun contentConsentOffIsItsOwnInboxStateNextToTheBannerToggle() {
        var contentEnabled by mutableStateOf(false)
        val scene = ImageComposeScene(800, 600, Density(1f)) {
            LuminaTheme {
                CompanionNotifications(
                    notifications = emptyList(),
                    available = true,
                    bannersEnabled = false,
                    onBannersEnabledChange = {},
                    contentEnabled = contentEnabled,
                    onContentEnabledChange = { contentEnabled = it },
                )
            }
        }
        try {
            scene.render()
            scene.nodes().first { it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            repeat(4) { scene.render(System.nanoTime() + it * 64_000_000L) }
            assertTrue("Message text is hidden for this computer." in scene.texts(), "Content off is distinct from empty")
            assertFalse("No notifications" in scene.texts(), "Content off must not read as an empty inbox")
            assertTrue("Show message text" in scene.texts(), "The consent switch sits next to the banner switch")
            assertTrue("Pop up new ones" in scene.texts())
        } finally {
            scene.close()
        }
    }
}
