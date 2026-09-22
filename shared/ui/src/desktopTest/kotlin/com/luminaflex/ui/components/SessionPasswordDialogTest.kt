package com.luminaflex.ui.components

import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import com.luminaflex.domain.model.VncAuthMode
import com.luminaflex.ui.theme.LuminaTheme
import com.luminaflex.ui.theme.omarchyWebsiteThemes
import java.io.File
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class SessionPasswordDialogTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun ImageComposeScene.draw() {
        Snapshot.sendApplyNotifications()
        render(System.nanoTime())
    }
    private fun ImageComposeScene.field(label: String) = nodes().single {
        it.config.getOrNull(SemanticsActions.SetText) != null &&
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
    }
    private fun ImageComposeScene.input(label: String, value: String) {
        field(label).config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))
        draw()
    }
    private fun ImageComposeScene.named(label: String) = nodes().single {
        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) ==
            true
    }
    private fun ImageComposeScene.connectButton() = nodes().first { node ->
        node.config.getOrNull(SemanticsActions.OnClick) != null &&
            descendants(node).any {
                it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Connect" } == true
            }
    }

    @Test fun vncModesPreserveCredentialsAndPasswordVisibilityReturnsFocus() {
        for (mode in VncAuthMode.entries) {
            val submitted = mutableListOf<Pair<String, String?>>()
            var visible by mutableStateOf(true)
            val scene = ImageComposeScene(900, 700, Density(1f)) {
                LuminaTheme {
                    LuminaVncPasswordDialog(visible, "Studio Mac", mode, onDismiss = { visible = false }, onSubmit = { password, user ->
                        submitted.add(
                            password to user,
                        )
                        visible = false
                    })
                }
            }
            try {
                scene.draw()
                assertTrue(scene.connectButton().config.contains(SemanticsProperties.Disabled))
                val needsUsername = mode == VncAuthMode.AUTO || mode == VncAuthMode.MACOS_LOGIN
                assertEquals(if (needsUsername) 2 else 1, scene.nodes().count { it.config.getOrNull(SemanticsActions.SetText) != null })
                if (needsUsername) {
                    scene.input("Username", "alice")
                    scene.field("Username").config[SemanticsActions.OnImeAction].action!!.invoke()
                    scene.draw()
                    assertTrue(scene.field("Password").config[SemanticsProperties.Focused])
                }
                scene.input("Password", " pass with spaces ")
                assertTrue(scene.field("Password").config.contains(SemanticsProperties.Password))
                scene.named("Show password").config[SemanticsActions.OnClick].action!!.invoke()
                scene.draw()
                assertEquals(
                    " pass with spaces ",
                    scene.field("Password").config[SemanticsProperties.EditableText].text,
                    "Reveal must display the password while retaining the secure keyboard type",
                )
                assertTrue(scene.field("Password").config[SemanticsProperties.Focused])
                scene.named("Hide password").config[SemanticsActions.OnClick].action!!.invoke()
                scene.draw()
                assertTrue(scene.field("Password").config.contains(SemanticsProperties.Password))
                assertNotEquals(
                    " pass with spaces ",
                    scene.field("Password").config[SemanticsProperties.EditableText].text,
                    "Hiding again must restore masked display text",
                )
                System.getenv("LUMINA_ONBOARDING_SCREENSHOTS")?.let { path ->
                    File(path).mkdirs()
                    File(
                        path,
                        "vnc-sign-in-${mode.name.lowercase()}.png",
                    ).writeBytes(scene.render(System.nanoTime()).encodeToData()!!.bytes)
                }
                scene.sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyDown))
                scene.sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyUp))
                scene.draw()
                assertEquals(listOf(" pass with spaces " to if (needsUsername) "alice" else null), submitted)
                assertFalse(visible)
            } finally {
                scene.close()
            }
        }
    }

    @Test fun gruvboxSignInKeepsFocusedAndUnfocusedFieldsVisibleAtPhoneAndDesktopSizes() {
        val gruvbox = omarchyWebsiteThemes.single { it.id == "gruvbox" }.colorScheme()
        for ((width, height) in listOf(390 to 800, 1100 to 800)) {
            val scene = ImageComposeScene(width, height, Density(1f)) {
                LuminaTheme(colorSchemeOverride = gruvbox) {
                    LuminaVncPasswordDialog(true, "Studio Mac", VncAuthMode.MACOS_LOGIN, onDismiss = {}, onSubmit = { _, _ -> })
                }
            }
            try {
                scene.draw()
                scene.input("Username", "alice")
                scene.field("Username").config[SemanticsActions.OnImeAction].action!!.invoke()
                scene.draw()
                scene.input("Password", "sample-password")
                assertTrue(scene.field("Password").config[SemanticsProperties.Focused])
                assertFalse(scene.field("Username").config.getOrNull(SemanticsProperties.Focused) == true)
                assertEquals("alice", scene.field("Username").config[SemanticsProperties.EditableText].text)
                assertFalse(scene.connectButton().config.contains(SemanticsProperties.Disabled))
                assertTrue(scene.connectButton().boundsInRoot.bottom <= height)
                System.getenv("LUMINA_ONBOARDING_SCREENSHOTS")?.let { path ->
                    File(path).mkdirs()
                    File(path, "gruvbox-sign-in-$width.png").writeBytes(scene.render(System.nanoTime()).encodeToData()!!.bytes)
                }
            } finally {
                scene.close()
            }
        }
    }

    @Test fun rdpCompactAndLargeTextLayoutsKeepSubmitReachableAndPreserveAccount() {
        for ((width, height, fontScale) in listOf(Triple(900, 700, 1f), Triple(390, 640, 1.5f), Triple(844, 390, 1.5f))) {
            var submitted: Triple<String, String, String?>? = null
            var dismissed = false
            val scene = ImageComposeScene(width, height, Density(1f, fontScale)) {
                LuminaTheme {
                    LuminaRdpPasswordDialog(true, "Office workstation", "alice", "CORP", { dismissed = true }, { password, user, domain ->
                        submitted =
                            Triple(password, user, domain)
                    })
                }
            }
            try {
                scene.draw()
                scene.input("Password", "secret")
                val button = scene.connectButton()
                assertTrue(button.boundsInRoot.height >= 48f)
                assertTrue(button.boundsInRoot.bottom <= height)
                assertTrue(scene.nodes().any { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null })
                System.getenv("LUMINA_ONBOARDING_SCREENSHOTS")?.let { path ->
                    File(path).mkdirs()
                    File(path, "rdp-sign-in-$width-$height.png").writeBytes(scene.render(System.nanoTime()).encodeToData()!!.bytes)
                }
                scene.field("Password").config[SemanticsActions.OnImeAction].action!!.invoke()
                assertEquals(Triple("secret", "alice", "CORP"), submitted)
                scene.named("Cancel").config[SemanticsActions.OnClick].action!!.invoke()
                assertTrue(dismissed)
            } finally {
                scene.close()
            }
        }
    }
}
