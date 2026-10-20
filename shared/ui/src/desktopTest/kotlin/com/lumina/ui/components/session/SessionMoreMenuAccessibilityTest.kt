package com.lumina.ui.components.session

import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.res.Res
import com.lumina.ui.res.session_back_to_session_menu
import com.lumina.ui.res.session_unavailable
import com.lumina.ui.res.ui_disconnect_ed28e0
import com.lumina.ui.res.ui_pointer_bc5de0
import com.lumina.ui.res.ui_reconnect_6988b1
import com.lumina.ui.res.ui_settings_c7f73b
import com.lumina.ui.res.ui_undo_39fc72
import com.lumina.ui.res.ui_view_69bd4e
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class SessionMoreMenuAccessibilityTest {
    @Test
    fun topLevelNavigationAndActionsExposeButtonRoles() {
        withMenu { menu ->
            menu.open()
            for (label in listOf(
                l10n(Res.string.ui_view_69bd4e),
                "Capture",
                l10n(Res.string.ui_pointer_bc5de0),
                l10n(Res.string.ui_undo_39fc72),
                l10n(Res.string.ui_settings_c7f73b),
                l10n(Res.string.ui_reconnect_6988b1),
                l10n(Res.string.ui_disconnect_ed28e0),
            )) {
                assertEquals(
                    Role.Button,
                    menu.action(label).config.getOrNull(SemanticsProperties.Role),
                    "$label must expose its action role",
                )
            }
            assertTrue(menu.events.isEmpty(), "Opening or inspecting a local menu must not invoke a remote action")
        }
    }

    @Test
    fun sectionRowsRetainRoleSelectionAndUnavailableReason() {
        withMenu { menu ->
            menu.open()
            menu.click(l10n(Res.string.ui_view_69bd4e))
            val back = menu.action("View")
            assertEquals(Role.Button, back.config.getOrNull(SemanticsProperties.Role))
            assertEquals(l10n(Res.string.session_back_to_session_menu), back.config.getOrNull(SemanticsProperties.StateDescription))
            val selected = menu.action("Selected mode")
            assertEquals(Role.Button, selected.config.getOrNull(SemanticsProperties.Role))
            assertEquals(true, selected.config.getOrNull(SemanticsProperties.Selected))
            val unavailable = menu.action("Unavailable mode")
            assertEquals(Role.Button, unavailable.config.getOrNull(SemanticsProperties.Role))
            assertEquals(false, unavailable.config.getOrNull(SemanticsProperties.Selected))
            assertNotNull(unavailable.config.getOrNull(SemanticsProperties.Disabled))
            assertEquals(
                l10n(Res.string.session_unavailable, "This mode is not supported."),
                unavailable.config.getOrNull(SemanticsProperties.StateDescription),
            )
            assertTrue(menu.events.isEmpty())
        }
    }

    @Test
    fun pointerHonorsDisabledStateAndDispatchesEnabledActionOnce() {
        withMenu { menu ->
            menu.open()
            menu.click(l10n(Res.string.ui_view_69bd4e))
            menu.pointerClick("Unavailable mode")
            assertTrue(menu.events.isEmpty())
            assertTrue(menu.hasAction("Selected mode"), "A disabled row must leave its menu open")
            menu.pointerClick("Selected mode")
            assertEquals(listOf("remote:mode"), menu.events)
            assertFalse(menu.hasAction("Selected mode"), "An enabled action must dismiss its menu")
            menu.open()
            menu.pointerClick(l10n(Res.string.ui_settings_c7f73b))
            assertEquals(listOf("remote:mode", "local:settings"), menu.events)
            assertFalse(menu.hasAction("Settings"))
        }
    }

    @Test
    fun keyboardNavigationAndEscapeStayLocalUntilAnActionIsChosen() {
        withMenu { menu ->
            menu.open()
            menu.key(Key.Tab)
            menu.key(Key.Enter)
            assertEquals(
                l10n(Res.string.session_back_to_session_menu),
                menu.action("View").config.getOrNull(SemanticsProperties.StateDescription),
            )
            assertTrue(menu.events.isEmpty(), "Keyboard section navigation must not execute an action")
            menu.key(Key.Escape)
            assertTrue(menu.hasAction("Settings"), "The first Escape must return from the section")
            menu.key(Key.Escape)
            assertFalse(menu.hasAction("Settings"), "The next Escape must dismiss the menu")
            assertTrue(menu.events.isEmpty(), "Menu navigation and dismissal must remain local")
        }
    }

    @Test
    fun directionLeftReturnsFromSectionWithoutInvokingAnAction() {
        withMenu { menu ->
            menu.open()
            menu.key(Key.Tab)
            menu.key(Key.Enter)
            assertEquals(
                l10n(Res.string.session_back_to_session_menu),
                menu.action("View").config.getOrNull(SemanticsProperties.StateDescription),
            )
            menu.key(Key.DirectionLeft)
            assertTrue(menu.hasAction("Settings"), "The section handler must receive keyboard events after navigation")
            assertTrue(menu.events.isEmpty())
        }
    }

    @Test
    fun outsideClickDismissesTheWholeSectionWithoutInvokingAnAction() {
        withMenu { menu ->
            menu.open()
            menu.click(l10n(Res.string.ui_view_69bd4e))
            menu.pointerOutside()
            assertFalse(menu.hasAction("Selected mode"))
            assertFalse(menu.hasAction("Settings"), "Outside dismissal must not navigate back to the root menu")
            assertTrue(menu.events.isEmpty())
        }
    }

    private fun withMenu(block: (MenuHarness) -> Unit) {
        val menu = MenuHarness()
        try {
            menu.settle()
            block(menu)
        } finally {
            menu.scene.close()
        }
    }

    private class MenuHarness {
        val events = mutableListOf<String>()
        private var frameTime = System.nanoTime()
        val scene = ImageComposeScene(600, 600, Density(1f)) {
            LuminaTheme {
                SessionMoreMenu(
                    groups = listOf(
                        SessionMenuGroup(
                            "View",
                            OmarchyHomeIcons.Window,
                            listOf(
                                SessionMenuAction("Selected mode", selected = true) { events += "remote:mode" },
                                SessionMenuAction(
                                    "Unavailable mode",
                                    enabled = false,
                                    unavailableReason = "This mode is not supported.",
                                    selected = false,
                                ) {
                                    events += "remote:unavailable"
                                },
                            ),
                        ),
                        SessionMenuGroup(
                            "Capture",
                            OmarchyHomeIcons.Window,
                            listOf(
                                SessionMenuAction("Capture action") {
                                    events +=
                                        "remote:capture"
                                },
                            ),
                        ),
                        SessionMenuGroup(
                            "Pointer",
                            OmarchyHomeIcons.Window,
                            listOf(
                                SessionMenuAction("Pointer action") {
                                    events +=
                                        "remote:pointer"
                                },
                            ),
                        ),
                    ),
                    undo = SessionMenuAction("Undo") { events += "remote:undo" },
                    onSettings = { events += "local:settings" },
                    onReconnect = { events += "remote:reconnect" },
                    onDisconnect = { events += "local:disconnect" },
                ) { open ->
                    Button(onClick = open) { Text("More") }
                }
            }
        }

        fun settle() {
            repeat(40) {
                Snapshot.sendApplyNotifications()
                frameTime += 16_666_667L
                scene.render(frameTime).close()
            }
        }

        fun open() = click("More")

        fun click(label: String) {
            assertNotNull(action(label).config.getOrNull(SemanticsActions.OnClick)?.action).invoke()
            settle()
        }

        fun pointerClick(label: String) {
            val bounds = action(label).boundsInRoot
            assertTrue(bounds.height >= 48f, "$label must retain its touch target")
            scene.sendPointerEvent(PointerEventType.Press, bounds.center, type = PointerType.Mouse)
            scene.sendPointerEvent(PointerEventType.Release, bounds.center, type = PointerType.Mouse)
            settle()
        }

        fun pointerOutside() {
            val outside = Offset(590f, 590f)
            scene.sendPointerEvent(PointerEventType.Press, outside, type = PointerType.Mouse)
            scene.sendPointerEvent(PointerEventType.Release, outside, type = PointerType.Mouse)
            settle()
        }

        fun key(key: Key) {
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
            settle()
        }

        fun action(label: String): SemanticsNode = nodes().single {
            it.config.getOrNull(SemanticsActions.OnClick) != null &&
                descendants(it).any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { text -> text.text == label }
                }
        }

        fun hasAction(label: String): Boolean = nodes().any {
            it.config.getOrNull(SemanticsActions.OnClick) != null &&
                descendants(it).any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { text -> text.text == label }
                }
        }

        private fun nodes() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
        private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    }
}
