package com.lumina.ui.components.home

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import com.lumina.domain.model.Platform
import com.lumina.domain.model.RemoteHost
import com.lumina.ui.res.Res
import com.lumina.ui.res.home_lumina
import com.lumina.ui.res.home_search_computers
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)
class HomeSearchShortcutTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    @Test fun nativeControlAndCommandKOpenSearchAndRestoreHomeFocusAfterDismissal() {
        var openings = 0
        var searchVisible by mutableStateOf(false)
        val scene = ImageComposeScene(840, 800, Density(1f)) {
            LuminaTheme {
                Column(
                    Modifier.homeSearchShortcut(
                        searchVisible = searchVisible,
                        onSearch = {
                            openings++
                            searchVisible = true
                        },
                    ),
                ) {
                    LuminaHomeBar(onShare = null, onOpenSettings = {}, compact = false)
                    OmarchyHome(
                        hosts = listOf(RemoteHost("studio", "Studio", Platform.LINUX)),
                        onAdd = {},
                        onConnect = {},
                        onSearch = {
                            openings++
                            searchVisible = true
                        },
                    )
                }
                if (searchVisible) ComputerSearchDialog(emptyList(), { searchVisible = false }, {})
            }
        }
        fun nodes() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
        var frame = System.nanoTime()
        fun draw() {
            // Advance the scene clock through dialog transitions and deferred
            // focus requests before dispatching the next keyboard shortcut.
            repeat(12) {
                Snapshot.sendApplyNotifications()
                frame += 16_666_667L
                scene.render(frame).close()
            }
            if (searchVisible) {
                val field = nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
                assertTrue(field.config[SemanticsProperties.Focused], "Search must receive keyboard focus when opened")
            }
        }
        fun key(key: Key, ctrl: Boolean = false, meta: Boolean = false) {
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown, isCtrlPressed = ctrl, isMetaPressed = meta))
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp, isCtrlPressed = ctrl, isMetaPressed = meta))
            draw()
        }
        try {
            draw()
            key(Key.K, ctrl = true)
            assertEquals(1, openings, "Ctrl+K must open search from initial native home focus")
            assertTrue(searchVisible)
            assertTrue(nodes().any { it.config.getOrNull(SemanticsActions.SetText) != null })
            key(Key.Escape)
            assertFalse(searchVisible)
            key(Key.K, meta = true)
            assertEquals(2, openings, "Command+K must work again after closing search")
            key(Key.Escape)
            val search = nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.home_search_computers)) == true
            }
            assertTrue(search.config[SemanticsActions.RequestFocus].action!!.invoke())
            draw()
            key(Key.K, ctrl = true)
            assertEquals(3, openings, "Shortcut must propagate from a focused home toolbar action")
            key(Key.Escape)
            assertFalse(searchVisible, "Escape must close the third search before the logo click")
            val logo = nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.home_lumina)) ==
                    true
            }
            scene.sendPointerEvent(PointerEventType.Press, logo.boundsInRoot.center, type = PointerType.Mouse)
            scene.sendPointerEvent(PointerEventType.Release, logo.boundsInRoot.center, type = PointerType.Mouse)
            draw()
            key(Key.K, meta = true)
            assertEquals(4, openings, "Clicking the logo must not disable the shortcut")
            key(Key.Escape)
            val searchButton = nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.home_search_computers)) == true
            }
            scene.sendPointerEvent(PointerEventType.Press, searchButton.boundsInRoot.center, type = PointerType.Mouse)
            scene.sendPointerEvent(PointerEventType.Release, searchButton.boundsInRoot.center, type = PointerType.Mouse)
            draw()
            assertEquals(5, openings, "A pointer click must open the real search dialog")
            assertTrue(
                nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }.config[SemanticsProperties.Focused],
                "Home shortcut recovery must not steal the new search field’s focus",
            )
            key(Key.Escape)
            assertFalse(searchVisible)
        } finally {
            scene.close()
        }
    }
}
