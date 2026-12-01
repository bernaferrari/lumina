package com.lumina.ui.security

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.security.PinHasher
import com.lumina.ui.components.LuminaPaletteFrame
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * iOS 26 draws Home and every pushed page as separate Compose roots. A lock raised by
 * any of them (the root going to the background) must cover every pushed page too.
 */
@OptIn(ExperimentalComposeUiApi::class)
class AppLockGatePagesTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> =
        if (!node.layoutInfo.isPlaced || node.config.getOrNull(SemanticsProperties.HideFromAccessibility) != null) {
            emptyList()
        } else {
            listOf(node) + node.children.flatMap(::descendants)
        }
    private fun ImageComposeScene.shows(tag: String) = semanticsOwners
        .flatMap { descendants(it.unmergedRootSemanticsNode) }
        .any { it.config.getOrNull(SemanticsProperties.TestTag) == tag }

    @Test
    fun lockingFromTheRootCoversPushedPagesAndUnlockingRevealsThem() {
        val pinHash = PinHasher.hash("2468")
        val config = LuminaConfig().let { it.copy(security = it.security.copy(requirePin = true, pinHash = pinHash)) }
        val session = AppLockSession()
        var disposedContents = 0
        fun root(tag: String) = ImageComposeScene(400, 600, Density(1f)) {
            LuminaTheme {
                AppLockGate(config = config, session = session) {
                    DisposableEffect(Unit) { onDispose { disposedContents++ } }
                    Box(Modifier.testTag(tag))
                }
            }
        }
        val home = root("home-content")
        val page = root("settings-page-content")
        var time = 0L
        fun frames() = repeat(3) {
            Snapshot.sendApplyNotifications()
            time += 16_000_000L
            home.render(time)
            page.render(time)
        }
        try {
            frames()
            assertFalse(page.shows("settings-page-content"), "A pushed page starts locked like Home")

            session.unlock(pinHash)
            frames()
            assertTrue(home.shows("home-content"))
            assertTrue(page.shows("settings-page-content"), "One unlock opens every page")

            // Home's background observer locks the shared session.
            session.lock()
            frames()
            assertFalse(home.shows("home-content"))
            assertFalse(page.shows("settings-page-content"), "A pushed page must not stay readable once the app locks")
            assertTrue(disposedContents == 0, "Lock must retain page and session owners")
            session.unlock(pinHash)
            frames()
            assertTrue(home.shows("home-content"))
            assertTrue(page.shows("settings-page-content"))
        } finally {
            home.close()
            page.close()
        }
    }

    @Test
    fun lockRemovesTheSeparatelyHostedSearchPalette() {
        val pinHash = PinHasher.hash("2468")
        val config = LuminaConfig().let { it.copy(security = it.security.copy(requirePin = true, pinHash = pinHash)) }
        val session = AppLockSession().apply { unlock(pinHash) }
        val paletteOpen = mutableStateOf(true)
        val scene = ImageComposeScene(400, 600, Density(1f)) {
            LuminaTheme {
                AppLockGate(config = config, session = session) {
                    if (paletteOpen.value) {
                        LuminaPaletteFrame(
                            onDismiss = { paletteOpen.value = false },
                            footer = "",
                            onSearchKey = { false },
                            searchField = {},
                        ) {
                            Box(Modifier.testTag("computer-search"))
                        }
                    }
                }
            }
        }
        var time = 0L
        fun frames() = repeat(3) {
            Snapshot.sendApplyNotifications()
            time += 16_000_000L
            scene.render(time)
        }
        try {
            frames()
            assertTrue(scene.shows("computer-search"))
            session.lock()
            frames()
            assertFalse(scene.shows("computer-search"))
            session.unlock(pinHash)
            frames()
            assertFalse(scene.shows("computer-search"), "Unlocking must not reopen the old search")
        } finally {
            scene.close()
        }
    }
}
