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
import com.lumina.ui.res.Res
import com.lumina.ui.res.session_diagnostic_codec_unavailable
import com.lumina.ui.res.session_pop_up_new_ones
import com.lumina.ui.res.session_show_message_text
import com.lumina.ui.res.session_unlocking
import com.lumina.ui.res.sui_host_is_locked
import com.lumina.ui.res.ui_message_text_is_hidden_for_this_computer_c11476
import com.lumina.ui.res.ui_no_notifications_cbce20
import com.lumina.ui.res.ui_the_computer_s_notifications_couldn_t_be_read_2e4500
import com.lumina.ui.res.ui_turn_on_screen_viewing_to_unlock_it_from_here_368e35
import com.lumina.ui.res.ui_type_your_password_on_the_stream_keyboard_to__6831a3
import com.lumina.ui.res.ui_unlock_4ac709
import com.lumina.ui.testing.l10n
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
            assertTrue(l10n(Res.string.sui_host_is_locked, "Omarchy") in scene.texts())
            val field = scene.nodes().first { it.config.getOrNull(SemanticsActions.SetText) != null }
            field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("hunter2"))
            scene.render(100_000_000L)
            scene.nodes().first {
                it.config.getOrNull(SemanticsActions.OnClick) != null &&
                    descendants(it).any { d ->
                        d.config.getOrNull(SemanticsProperties.Text)?.any { t ->
                            t.text ==
                                l10n(Res.string.ui_unlock_4ac709)
                        } ==
                            true
                    }
            }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.render(200_000_000L)
            assertEquals(listOf("hunter2"), typed)
            assertTrue(l10n(Res.string.session_unlocking) in scene.texts())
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
            assertTrue(l10n(Res.string.ui_turn_on_screen_viewing_to_unlock_it_from_here_368e35) in scene.texts())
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
            assertTrue(l10n(Res.string.sui_host_is_locked, "Omarchy") in scene.texts())
            // The honest locked state stays; typing moves to the streamed screen.
            assertTrue(l10n(Res.string.ui_type_your_password_on_the_stream_keyboard_to__6831a3) in scene.texts())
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
            assertTrue(l10n(Res.string.session_pop_up_new_ones) in scene.texts(), "The one consent toggle lives in the inbox")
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
            assertTrue(l10n(Res.string.ui_no_notifications_cbce20) in quiet.texts())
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
            assertTrue(l10n(Res.string.session_diagnostic_codec_unavailable) in outage.texts(), "The indicator shows the provider state")
            outage.nodes().first { it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            repeat(4) { outage.render(16_000_000L + it * 64_000_000L) }
            assertTrue(l10n(Res.string.ui_the_computer_s_notifications_couldn_t_be_read_2e4500) in outage.texts())
            assertFalse(l10n(Res.string.ui_no_notifications_cbce20) in outage.texts(), "An outage is not an empty inbox")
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
            assertTrue(
                l10n(Res.string.ui_message_text_is_hidden_for_this_computer_c11476) in scene.texts(),
                "Content off is distinct from empty",
            )
            assertFalse(l10n(Res.string.ui_no_notifications_cbce20) in scene.texts(), "Content off must not read as an empty inbox")
            assertTrue(l10n(Res.string.session_show_message_text) in scene.texts(), "The consent switch sits next to the banner switch")
            assertTrue(l10n(Res.string.session_pop_up_new_ones) in scene.texts())
        } finally {
            scene.close()
        }
    }
}
