package com.lumina.ui.components

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.*
import com.lumina.domain.model.VncAuthMode
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class SignInFocusTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    @Test fun pointerOpenedSignInFocusesFirstMissingCredentialAndEscapeCancels() {
        val pointerMode = object : InputModeManager {
            override val inputMode: InputMode = InputMode.Touch
            override fun requestInputMode(inputMode: InputMode): Boolean = false
        }
        for (rdp in listOf(false, true)) {
            for (username in listOf(null, "alice")) {
                var dismissed = false
                var submitted = false
                val scene = ImageComposeScene(900, 700) {
                    LuminaTheme {
                        CompositionLocalProvider(LocalInputModeManager provides pointerMode) {
                            if (rdp) {
                                LuminaRdpPasswordDialog(true, "Office", username, onDismiss = { dismissed = true }, onSubmit = { _, _, _ ->
                                    submitted =
                                        true
                                })
                            } else {
                                LuminaVncPasswordDialog(true, "Office", VncAuthMode.MACOS_LOGIN, username, onDismiss = {
                                    dismissed = true
                                }, onSubmit = { _, _ ->
                                    submitted =
                                        true
                                })
                            }
                        }
                    }
                }
                try {
                    repeat(2) {
                        Snapshot.sendApplyNotifications()
                        scene.render(System.nanoTime())
                    }
                    val fields = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }.filter {
                        it.config.getOrNull(SemanticsActions.SetText) !=
                            null
                    }
                    val target = if (username == null) "Username" else "Password"
                    assertTrue(
                        fields.single {
                            target in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                        }.config[SemanticsProperties.Focused],
                        "$target should focus after a desktop pointer click",
                    )
                    scene.sendKeyEvent(KeyEvent(Key.Escape, KeyEventType.KeyDown))
                    assertTrue(dismissed)
                    assertFalse(submitted)
                } finally {
                    scene.close()
                }
            }
        }
    }
}
