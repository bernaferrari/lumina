package com.lumina.ui.security

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class LegacyPinEntryTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    @Test fun aPreviouslyCreatedUnicodePinCanStillBePastedAndUnlocked() {
        var submitted = ""
        var unlocked = false
        val scene = ImageComposeScene(400, 800, Density(1f)) {
            LuminaTheme {
                AppLockScreen(
                    biometricAvailable = false,
                    biometricEnabled = false,
                    onUnlock = {
                        submitted = it
                        it == "١٢٣٤"
                    },
                    onBiometricUnlock = null,
                    onUnlocked = { unlocked = true },
                )
            }
        }
        fun nodes() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
        try {
            scene.render(System.nanoTime())
            nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
                .config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("١٢٣٤"))
            Snapshot.sendApplyNotifications()
            scene.render(System.nanoTime())
            nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
                .config[SemanticsActions.OnImeAction].action!!.invoke()
            assertEquals("١٢٣٤", submitted)
            assertTrue(unlocked)
        } finally {
            scene.close()
        }
    }
}
