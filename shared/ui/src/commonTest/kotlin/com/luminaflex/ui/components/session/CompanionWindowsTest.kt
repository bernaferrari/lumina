package com.luminaflex.ui.components.session

import com.luminaflex.engine.protocol.*
import kotlin.test.*

class CompanionWindowsTest {
    private val snapshot = DesktopCompanionSnapshot(
        schema = 1,
        supported = true,
        videoEnabled = false,
        workspaces = listOf(DesktopCompanionWorkspace(1, "web", true, 2), DesktopCompanionWorkspace(2, "code", false, 1)),
        windows = listOf(
            DesktopCompanionWindow("a", "Browser", "Chromium", 1, false),
            DesktopCompanionWindow("b", "Project", "Editor", 2, false),
            DesktopCompanionWindow("c", "Terminal", "Alacritty", 1, true),
        ),
    )

    @Test fun browsingFollowsWorkspaceAndPrioritizesFocusedWindow() {
        assertEquals(listOf("c", "a"), companionVisibleWindows(snapshot, "", false).map { it.address })
        assertEquals(
            listOf("b"),
            companionVisibleWindows(
                snapshot.copy(
                    workspaces = snapshot.workspaces.map {
                        it.copy(active = it.id == 2)
                    },
                ),
                "",
                false,
            ).map { it.address },
        )
    }

    @Test fun searchAndExplicitAllCanReachOtherWorkspaces() {
        assertEquals(listOf("b"), companionVisibleWindows(snapshot, " EDITOR ", false).map { it.address })
        assertEquals(3, companionVisibleWindows(snapshot, "", true).size)
    }

    @Test fun missingWorkspaceDoesNotHideWindows() {
        assertEquals(3, companionVisibleWindows(snapshot.copy(workspaces = emptyList()), "", false).size)
    }

    @Test fun carouselUsesSpatialOrderInsteadOfInternalAddresses() {
        val spatial = snapshot.copy(
            windows = listOf(
                snapshot.windows[0].copy(address = "z", x = 0, y = 0),
                snapshot.windows[2].copy(address = "a", x = 900, y = 0),
                snapshot.windows[1].copy(x = -100, y = 0),
            ),
        )
        assertEquals(listOf("z", "a"), carouselWindows(spatial).map { it.address })
    }

    @Test fun arrowsDispatchHostDirectionalFocusNotCarouselIndices() {
        val advertised = snapshot.copy(
            shortcuts = listOf(
                DesktopCompanionShortcut("semantic:focus_left", "Focus left", ""),
                DesktopCompanionShortcut("semantic:focus_right", "Focus right", ""),
            ),
        )
        assertEquals(DesktopCompanionAction("shortcut", "semantic:focus_left"), carouselDirection(advertised, true, false))
        assertEquals(DesktopCompanionAction("shortcut", "semantic:focus_right"), carouselDirection(advertised, true, true))
        assertNull(carouselDirection(advertised, false, true))
        assertNull(carouselDirection(snapshot, true, true))
    }

    @Test fun revisionedCarouselRequestWaitsForHostConfirmation() {
        assertEquals(
            "window-a",
            confirmedCarouselRequest("window-a", 12, 12, "window-b"),
        )
        assertNull(confirmedCarouselRequest("window-a", 12, 13, "window-b"))
        assertNull(confirmedCarouselRequest("window-a", 12, 12, "window-a"))
    }

    @Test fun legacyCarouselRequestUsesTheBoundedFallback() {
        assertEquals(
            "window-a",
            confirmedCarouselRequest("window-a", null, 0, "window-b"),
        )
    }

    @Test fun carouselRequestFallbackExpiresUnchangedRequestWithoutHostConfirmation() {
        assertFalse(
            shouldExpireCarouselRequest(
                "window-a",
                12,
                "window-a",
                12,
                elapsedMillis = 1_999,
            ),
        )
        assertTrue(
            shouldExpireCarouselRequest(
                "window-a",
                12,
                "window-a",
                12,
                elapsedMillis = 2_000,
            ),
        )
        assertFalse(
            shouldExpireCarouselRequest(
                "window-b",
                12,
                "window-a",
                12,
                elapsedMillis = 2_000,
            ),
        )
        assertFalse(
            shouldExpireCarouselRequest(
                "window-a",
                13,
                "window-a",
                12,
                elapsedMillis = 2_000,
            ),
        )
    }
}
