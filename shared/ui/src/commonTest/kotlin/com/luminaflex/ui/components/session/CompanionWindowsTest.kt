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

    private fun focusRequest(snapshot: DesktopCompanionSnapshot, target: String = "b") = CarouselFocusRequest(
        actionId = "carousel-focus-test",
        targetAddress = target,
        focusedAddressAtRequest = snapshot.windows.firstOrNull { it.focused }?.address,
        revisionAtRequest = snapshot.revisionToken,
    )

    private fun revisionedCarouselSnapshot(focused: String, revision: Long): DesktopCompanionSnapshot {
        val windows = listOf(
            DesktopCompanionWindow("a", "A", "Terminal", 1, focused == "a", x = 0, y = 0),
            DesktopCompanionWindow("b", "B", "Browser", 1, focused == "b", x = 800, y = 0),
            DesktopCompanionWindow("c", "C", "Editor", 1, focused == "c", x = 1600, y = 0),
        )
        return snapshot.copy(
            workspaces = listOf(DesktopCompanionWorkspace(1, "web", true, windows.size)),
            windows = windows,
            generation = 3,
            revision = revision,
        )
    }

    @Test fun delayedCarouselFocusAcknowledgementWaitsForTargetConfirmation() {
        val before = revisionedCarouselSnapshot(focused = "a", revision = 10)
        val request = focusRequest(before)

        assertEquals(CarouselFocusObservation.WAITING, observeCarouselFocusRequest(request, before, enabled = true))
        assertEquals(
            DesktopCompanionAction("focus_window", "b", "carousel-focus-test", generation = 3, revision = 10),
            request.action(),
        )
        assertEquals(
            CarouselFocusObservation.WAITING,
            observeCarouselFocusRequest(request, before.copy(revision = 11), enabled = true),
        )

        val confirmed = before.copy(
            revision = 12,
            windows = before.windows.map { it.copy(focused = it.address == "b") },
        )
        assertEquals(CarouselFocusObservation.CONFIRMED, observeCarouselFocusRequest(request, confirmed, enabled = true))
    }

    @Test fun carouselReorderingStaysPendingButHostOriginatedFocusChangeRejectsRequest() {
        val before = revisionedCarouselSnapshot(focused = "a", revision = 20)
        val request = focusRequest(before)
        val reordered = before.copy(
            revision = 21,
            windows = before.windows.map {
                when (it.address) {
                    "a" -> it.copy(x = 1600)
                    "b" -> it.copy(x = 0)
                    else -> it.copy(x = 800)
                }
            },
        )
        assertEquals(CarouselFocusObservation.WAITING, observeCarouselFocusRequest(request, reordered, enabled = true))

        val hostChanged = reordered.copy(
            revision = 22,
            windows = reordered.windows.map { it.copy(focused = it.address == "c") },
        )
        assertEquals(CarouselFocusObservation.REJECTED, observeCarouselFocusRequest(request, hostChanged, enabled = true))
    }

    @Test fun disappearingCarouselTargetCancelsWithoutRetargetingAnotherWindow() {
        val before = revisionedCarouselSnapshot(focused = "a", revision = 30)
        val request = focusRequest(before)
        val disappeared = before.copy(
            revision = 31,
            workspaces = listOf(
                DesktopCompanionWorkspace(1, "web", true, 2),
                DesktopCompanionWorkspace(2, "code", false, 1),
            ),
            windows = before.windows.map { if (it.address == "b") it.copy(workspaceId = 2) else it },
        )

        assertEquals(CarouselFocusObservation.DISAPPEARED, observeCarouselFocusRequest(request, disappeared, enabled = true))
    }

    @Test fun legacyCarouselSnapshotStillWaitsForExplicitConfirmationOrRejection() {
        val before = revisionedCarouselSnapshot(focused = "a", revision = 40).copy(generation = 0, revision = 0)
        val request = focusRequest(before)

        assertEquals(CarouselFocusObservation.WAITING, observeCarouselFocusRequest(request, before, enabled = true))
        assertEquals(CarouselFocusObservation.REJECTED, observeCarouselFocusRequest(request, before, enabled = false))
        assertEquals(
            CarouselFocusObservation.CONFIRMED,
            observeCarouselFocusRequest(
                request,
                before.copy(windows = before.windows.map { it.copy(focused = it.address == "b") }),
                enabled = true,
            ),
        )
    }
}
