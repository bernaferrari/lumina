package com.lumina.ui.viewmodel.session

import com.lumina.engine.protocol.*
import kotlin.test.*

class CompanionActionFeedbackTest {
    @Test fun aLeafDenialOrUnsupportedAppDoesNotMarkTheCompanionUnavailable() {
        val action = DesktopCompanionAction("menu_action", "launch.chatgpt")
        for ((error, expectedMessage) in listOf(
            DeniedProtocolOperation("This app is not allowed to access the network.") to
                "This device isn’t allowed to do that. You can change what it may do on the computer.",
            UnsupportedProtocolOperation("This app was not found on the computer.") to
                "That didn’t work on your computer. Try again.",
        )) {
            val failure = companionActionFailure(action, error, connectionAvailable = true)
            assertNull(failure.availabilityError, "Typed operation failures take precedence over transport keyword matching")
            assertEquals(expectedMessage, failure.feedback.message)
            assertTrue(failure.feedback.failed)
        }
    }

    @Test fun aHostCommandTimeoutKeepsHealthyControlsAndUsesPlainFeedback() {
        val failure = companionActionFailure(
            DesktopCompanionAction("menu_action", "launch.chatgpt"),
            FailedProtocolOperation("Timed out waiting for 5000 ms"),
            connectionAvailable = true,
        )
        assertNull(failure.availabilityError)
        assertEquals("The computer did not finish this command. Check its state before trying again.", failure.feedback.message)
    }

    @Test fun actualTransportTimeoutOrUnavailableCompanionStillBlocksControls() {
        for (error in listOf(
            com.lumina.engine.rust.FfiException("Timed out waiting for 5000 ms", code = "Timeout"),
            UnavailableProtocolOperation("Desktop controls are unavailable."),
        )) {
            val failure = companionActionFailure(DesktopCompanionAction("menu_action", "launch.chatgpt"), error, true)
            assertEquals(failure.feedback.message, failure.availabilityError)
            assertFalse(failure.feedback.message.contains("5000"))
        }
    }

    @Test fun aDisconnectedOwnerCannotKeepControlsEnabledBecauseItsLastActionWasOnlyDenied() {
        val failure = companionActionFailure(
            DesktopCompanionAction("menu_action", "launch.chatgpt"),
            DeniedProtocolOperation("This app is not allowed."),
            connectionAvailable = false,
        )
        assertEquals("The connection was interrupted. Reconnect to continue.", failure.availabilityError)
    }

    private fun snapshot(
        activeWorkspace: Int = 1,
        windowWorkspace: Int = activeWorkspace,
        conditional: Boolean = true,
        focused: Boolean = true,
        floating: Boolean = false,
        x: Int? = 0,
        y: Int? = 0,
        width: Int? = 800,
        height: Int? = 600,
        viewport: DesktopCompanionViewport? = null,
        operation: DesktopCompanionOperation? = null,
        windows: List<DesktopCompanionWindow>? = null,
    ) = DesktopCompanionSnapshot(
        schema = 1,
        supported = true,
        videoEnabled = false,
        capabilities = if (conditional) listOf("conditional_window_move") else emptyList(),
        workspaces = listOf(
            DesktopCompanionWorkspace(1, "1", activeWorkspace == 1, 1),
            DesktopCompanionWorkspace(2, "2", activeWorkspace == 2, 1),
        ),
        windows = windows ?: listOf(
            DesktopCompanionWindow(
                address = "0xabc",
                title = "Terminal",
                app = "foot",
                workspaceId = windowWorkspace,
                focused = focused,
                x = x,
                y = y,
                width = width,
                height = height,
                floating = floating,
            ),
        ),
        operation = operation,
        workspaceViewport = viewport,
    )

    @Test fun confirmedMoveOffersConditionalUndo() {
        val feedback = companionActionFeedback(
            DesktopCompanionAction("move_window_to_workspace", "0xabc@2"),
            snapshot(windowWorkspace = 1),
            snapshot(windowWorkspace = 2),
        )
        assertEquals("Moved to workspace 2", feedback.message)
        assertEquals("0xabc@1@2", feedback.validUndo(snapshot(windowWorkspace = 2))?.target)
        assertNull(feedback.validUndo(snapshot(windowWorkspace = 1)))
        assertNull(feedback.validUndo(snapshot(windowWorkspace = 2, conditional = false)))
    }

    @Test fun unconfirmedMoveAndLegacyHostNeverOfferUndo() {
        val action = DesktopCompanionAction("move_window_to_workspace", "0xabc@2")
        assertNull(companionActionFeedback(action, snapshot(windowWorkspace = 1), snapshot(windowWorkspace = 1)).undo)
        assertNull(companionActionFeedback(action, snapshot(windowWorkspace = 1), snapshot(windowWorkspace = 2, conditional = false)).undo)
    }

    @Test fun keyAcceptanceDoesNotClaimAppChanged() {
        assertEquals(
            "Key sent to app",
            companionActionFeedback(DesktopCompanionAction("remote_key", "enter"), snapshot(1), snapshot(1)).message,
        )
    }

    @Test fun undoDoesNotGenerateAnotherUndo() {
        assertNull(
            companionActionFeedback(
                DesktopCompanionAction("move_window_to_workspace", "0xabc@1@2"),
                snapshot(windowWorkspace = 2),
                snapshot(windowWorkspace = 1),
            ).undo,
        )
    }

    @Test fun confirmedWorkspaceAndFocusUseReturnedIdentity() {
        assertEquals(
            "Workspace 2 opened",
            companionActionFeedback(
                DesktopCompanionAction("workspace", "2"),
                snapshot(activeWorkspace = 1),
                snapshot(activeWorkspace = 2),
            ).message,
        )
        assertEquals(
            "Switched to Terminal",
            companionActionFeedback(
                DesktopCompanionAction("focus_window", "0xabc"),
                snapshot(focused = false),
                snapshot(focused = true),
            ).message,
        )
    }

    @Test fun confirmedFloatingAndResizeDescribeTheAppliedState() {
        assertEquals(
            "Floating enabled for Terminal",
            companionActionFeedback(
                DesktopCompanionAction("floating_window", "0xabc"),
                snapshot(floating = false),
                snapshot(floating = true),
            ).message,
        )
        assertEquals(
            "Resized Terminal to 880×680",
            companionActionFeedback(
                DesktopCompanionAction("resize_window", "0xabc@bottom_right@880@680"),
                snapshot(width = 800, height = 600),
                snapshot(width = 880, height = 680),
            ).message,
        )
    }

    @Test fun fullscreenRequiresViewportGeometryAndReportsOnlyAConfirmedToggle() {
        val viewport = DesktopCompanionViewport(0, 0, 1920, 1080)
        assertEquals(
            "Fullscreen enabled for Terminal",
            companionActionFeedback(
                DesktopCompanionAction("fullscreen_window", "0xabc"),
                snapshot(width = 800, height = 600, viewport = viewport),
                snapshot(width = 1920, height = 1080, viewport = viewport),
            ).message,
        )
        assertEquals(
            "Desktop accepted action",
            companionActionFeedback(
                DesktopCompanionAction("fullscreen_window", "0xabc"),
                snapshot(width = 800, height = 600),
                snapshot(width = 1920, height = 1080),
            ).message,
        )
    }

    @Test fun reorderIsReportedOnlyWhenWindowGeometryIsExchanged() {
        val sourceBefore = DesktopCompanionWindow("0xabc", "Terminal", "foot", 1, true, 0, 0, 800, 600)
        val targetBefore = DesktopCompanionWindow("0xdef", "Browser", "firefox", 1, false, 800, 0, 800, 600)
        val sourceAfter = sourceBefore.copy(x = 800)
        val targetAfter = targetBefore.copy(x = 0)
        assertEquals(
            "Reordered windows",
            companionActionFeedback(
                DesktopCompanionAction("reorder_window", "0xabc@0xdef@before"),
                snapshot(windows = listOf(sourceBefore, targetBefore)),
                snapshot(windows = listOf(sourceAfter, targetAfter)),
            ).message,
        )
        assertEquals(
            "Desktop accepted action",
            companionActionFeedback(
                DesktopCompanionAction("reorder_window", "0xabc@0xdef@before"),
                snapshot(windows = listOf(sourceBefore, targetBefore)),
                snapshot(windows = listOf(sourceBefore, targetBefore)),
            ).message,
        )
    }

    @Test fun operationFeedbackRequiresAHostReportedOperationState() {
        assertEquals(
            "Launch app started",
            companionActionFeedback(
                DesktopCompanionAction("menu_action", "apps.terminal"),
                snapshot(),
                snapshot(operation = DesktopCompanionOperation("Launch app", "running")),
            ).message,
        )
        assertEquals(
            "Desktop accepted action",
            companionActionFeedback(
                DesktopCompanionAction("menu_action", "apps.terminal"),
                snapshot(),
                snapshot(),
            ).message,
        )
    }
}
