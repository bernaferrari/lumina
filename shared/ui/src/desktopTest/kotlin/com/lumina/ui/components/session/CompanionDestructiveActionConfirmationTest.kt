package com.lumina.ui.components.session

import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import com.lumina.domain.model.CompanionFavorite
import com.lumina.domain.model.CompanionFavoriteSource
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionKeybind
import com.lumina.engine.protocol.DesktopCompanionMenuItem
import com.lumina.engine.protocol.DesktopCompanionOperation
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.DesktopCompanionWorkspace
import com.lumina.ui.res.Res
import com.lumina.ui.res.continue_label
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class CompanionDestructiveActionConfirmationTest {
    private val shutdown = DesktopCompanionAction("menu_action", "system.shutdown")
    private val item = DesktopCompanionMenuItem("system.shutdown", label = "Shut down", action = shutdown)
    private val snapshot = DesktopCompanionSnapshot(schema = 1, supported = true, videoEnabled = false, menu = listOf(item))

    @Test fun palettePointerAndEnterRequireConfirmationBeforeDestructiveAction() {
        for (keyboard in listOf(false, true)) {
            val invoked = mutableListOf<DesktopCompanionAction>()
            var dismissals = 0
            val scene = ImageComposeScene(1280, 720, Density(1f)) {
                LuminaTheme {
                    CompanionCommandPalette(snapshot, true, invoked::add, { dismissals++ })
                }
            }
            try {
                scene.settle()
                if (keyboard) {
                    scene.sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyDown))
                    scene.sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyUp))
                    scene.settle()
                } else {
                    scene.click("Shut down")
                }
                assertTrue(invoked.isEmpty(), "Selecting a destructive action must not execute it")
                assertEquals(0, dismissals, "The palette stays present until confirmation")
                scene.click(l10n(Res.string.continue_label))
                assertEquals(listOf(shutdown.scopedTo(snapshot)), invoked)
                assertEquals(1, dismissals)
            } finally {
                scene.close()
            }
        }
    }

    @Test fun existingDestructivePinRequiresConfirmationAndRevalidatesItsCurrentAction() {
        val invoked = mutableListOf<DesktopCompanionAction>()
        var current by mutableStateOf(snapshot)
        val scene = ImageComposeScene(1280, 720, Density(1f)) {
            LuminaTheme {
                CompanionActionDeck(
                    snapshot = current,
                    favorites = listOf(CompanionFavorite(CompanionFavoriteSource.MENU, item.id, item.label)),
                    enabled = true,
                    onInvoke = invoked::add,
                    onToggle = {},
                )
            }
        }
        try {
            scene.settle()
            scene.click("Shut down")
            assertTrue(invoked.isEmpty())
            current = snapshot.copy(menu = emptyList())
            scene.settle()
            val confirm = scene.button(l10n(Res.string.continue_label))
            assertNotNull(confirm.config.getOrNull(SemanticsProperties.Disabled), "A removed action must not remain confirmable")
            assertTrue(invoked.isEmpty())
        } finally {
            scene.close()
        }
    }

    @Test fun pinnedDestructiveActionInvokesOnlyAfterConfirmation() {
        val invoked = mutableListOf<DesktopCompanionAction>()
        val scene = ImageComposeScene(1280, 720, Density(1f)) {
            LuminaTheme {
                CompanionActionDeck(
                    snapshot = snapshot,
                    favorites = listOf(CompanionFavorite(CompanionFavoriteSource.MENU, item.id, item.label)),
                    enabled = true,
                    onInvoke = invoked::add,
                    onToggle = {},
                )
            }
        }
        try {
            scene.settle()
            scene.click("Shut down")
            assertTrue(invoked.isEmpty())
            scene.click(l10n(Res.string.continue_label))
            assertEquals(listOf(shutdown), invoked)
        } finally {
            scene.close()
        }
    }

    @Test fun busyHostOperationBlocksPaletteMenuCommandsBeforeTheyCanRun() {
        val invoked = mutableListOf<DesktopCompanionAction>()
        val busy = snapshot.copy(operation = DesktopCompanionOperation("Theme", "running"))
        val scene = ImageComposeScene(1280, 720, Density(1f)) {
            LuminaTheme { CompanionCommandPalette(busy, true, invoked::add, {}) }
        }
        try {
            scene.settle()
            assertNotNull(scene.button("Shut down").config.getOrNull(SemanticsProperties.Disabled))
            scene.sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyDown))
            scene.sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyUp))
            scene.settle()
            assertTrue(invoked.isEmpty())
            assertFalse(scene.nodes().any { it.hasText(l10n(Res.string.continue_label)) })
        } finally {
            scene.close()
        }
    }

    @Test fun busyHostOperationStillAllowsWorkspaceNavigation() {
        val invoked = mutableListOf<DesktopCompanionAction>()
        val busy = snapshot.copy(
            operation = DesktopCompanionOperation("Theme", "running"),
            workspaces = listOf(DesktopCompanionWorkspace(2, "2", false, 0)),
        )
        val scene = ImageComposeScene(1280, 720, Density(1f)) {
            LuminaTheme { CompanionCommandPalette(busy, true, invoked::add, {}) }
        }
        try {
            scene.settle()
            scene.sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyDown))
            scene.sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyUp))
            scene.settle()
            assertEquals(listOf(DesktopCompanionAction("workspace", "2").scopedTo(busy)), invoked)
        } finally {
            scene.close()
        }
    }

    @Test fun busyHostOperationStillAllowsLiveRawKeyBindings() {
        var chords = 0
        val busy = snapshot.copy(
            operation = DesktopCompanionOperation("Theme", "running"),
            menu = emptyList(),
            keybinds = listOf(DesktopCompanionKeybind(key = "A", description = "Type A")),
        )
        val scene = ImageComposeScene(1280, 720, Density(1f)) {
            LuminaTheme { CompanionCommandPalette(busy, true, {}, {}, onChord = { chords++ }) }
        }
        try {
            scene.settle()
            scene.sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyDown))
            scene.sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyUp))
            scene.settle()
            assertEquals(1, chords)
        } finally {
            scene.close()
        }
    }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun SemanticsNode.hasText(label: String) = config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
    private fun ImageComposeScene.button(label: String) = nodes().single {
        it.hasText(label) && it.config.getOrNull(SemanticsActions.OnClick) != null
    }
    private fun ImageComposeScene.click(label: String) {
        button(label).config[SemanticsActions.OnClick].action!!.invoke()
        settle()
    }
    private fun ImageComposeScene.settle() {
        repeat(5) {
            Snapshot.sendApplyNotifications()
            render(System.nanoTime()).close()
        }
    }
}
