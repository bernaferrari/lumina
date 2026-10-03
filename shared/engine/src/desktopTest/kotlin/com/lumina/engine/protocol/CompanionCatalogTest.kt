package com.lumina.engine.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame

class CompanionCatalogTest {
    private val previous = DesktopCompanionSnapshot(
        schema = 1,
        supported = true,
        videoEnabled = true,
        catalogRevision = "catalog-one",
        menu = listOf(DesktopCompanionMenuItem("app", label = "App")),
        capabilities = listOf("remote_navigation"),
        keybinds = listOf(DesktopCompanionKeybind(key = "A", description = "Launch app")),
        theme = DesktopCompanionTheme("Test", "#111111", "#ffffff", "#00ff00"),
        revision = 10,
    )

    @Test
    fun acknowledgedCatalogIsRestoredWithoutReplacingFreshDesktopStateOrControlTokens() {
        val response = DesktopCompanionSnapshot(
            schema = 1,
            supported = true,
            videoEnabled = false,
            catalogRevision = "catalog-one",
            catalogUnchanged = true,
            menuLoading = true,
            locked = true,
            revision = 11,
            workspaces = listOf(DesktopCompanionWorkspace(2, "Work", true, 3)),
        )
        val restored = response.restoreCatalogFrom(previous)
        assertSame(previous.menu, restored.menu)
        assertSame(previous.capabilities, restored.capabilities)
        assertEquals(previous.theme, restored.theme)
        assertEquals(previous.keybinds, restored.keybinds)
        assertEquals(response.workspaces, restored.workspaces)
        assertEquals(response.locked, restored.locked)
        assertEquals(response.videoEnabled, restored.videoEnabled)
        assertEquals(response.revision, restored.revision)
        assertEquals(response.menuLoading, restored.menuLoading)
        assertFalse(restored.catalogUnchanged)
    }

    @Test
    fun missingOrMismatchedCatalogCannotSilentlyPublishAnEmptyOrStaleMenu() {
        val response = previous.copy(menu = emptyList(), catalogUnchanged = true)
        assertFailsWith<FailedProtocolOperation> { response.restoreCatalogFrom(null) }
        assertFailsWith<FailedProtocolOperation> { response.restoreCatalogFrom(previous.copy(catalogRevision = "other")) }
    }

    @Test
    fun completeCatalogReplacesPreviousContentAndOldHostsKeepTheirFullSnapshotContract() {
        val complete = previous.copy(catalogRevision = "new", menu = listOf(DesktopCompanionMenuItem("new", label = "New")))
        assertSame(complete, complete.restoreCatalogFrom(previous))
        val unversioned = previous.copy(catalogRevision = null)
        assertSame(unversioned, unversioned.restoreCatalogFrom(null))
    }
}
