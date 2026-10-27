package com.lumina.ui.viewmodel.session

import com.lumina.engine.protocol.*
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_app_launch_requested
import com.lumina.ui.res.msg_app_open_requested
import com.lumina.ui.res.msg_default_agent_change_not_allowed
import com.lumina.ui.res.msg_desktop_accepted_action
import com.lumina.ui.res.msg_desktop_controls_are_unavailable_reconnect_to
import com.lumina.ui.res.msg_floating_enabled_for
import com.lumina.ui.res.msg_fullscreen_enabled_for
import com.lumina.ui.res.msg_installation_not_allowed
import com.lumina.ui.res.msg_key_sent_to_app
import com.lumina.ui.res.msg_moved_to_workspace
import com.lumina.ui.res.msg_reordered_windows
import com.lumina.ui.res.msg_resized_to
import com.lumina.ui.res.msg_switched_to
import com.lumina.ui.res.msg_that_didn_t_work_on_your
import com.lumina.ui.res.msg_the_computer_did_not_finish_this
import com.lumina.ui.res.msg_the_connection_was_interrupted_reconnect_to
import com.lumina.ui.res.msg_this_device_isn_t_allowed_to
import com.lumina.ui.res.msg_workspace_opened
import com.lumina.ui.text.assertText
import kotlin.test.*

class CompanionActionFeedbackTest {
    @Test fun installerPermissionDenialExplainsThatTheInstalledAppCanBeOpened() {
        val failure = companionActionFailure(
            DesktopCompanionAction("menu_action", "install.ai.grok-bot"),
            DeniedProtocolOperation("This computer does not allow this. Enable it in the host's sharing setup."),
            connectionAvailable = true,
        )
        assertNull(failure.availabilityError)
        assertTrue(failure.feedback.failed)
        assertText(Res.string.msg_installation_not_allowed, failure.feedback.message)
    }

    @Test fun defaultAgentPermissionDenialExplainsHowToLaunchInstead() {
        val failure = companionActionFailure(
            DesktopCompanionAction("menu_action", "setup.default.agent.grok"),
            DeniedProtocolOperation("companion admin permission is disabled on this computer"),
            connectionAvailable = true,
        )
        assertNull(failure.availabilityError)
        assertTrue(failure.feedback.failed)
        assertText(Res.string.msg_default_agent_change_not_allowed, failure.feedback.message)
    }

    @Test fun aLeafDenialOrUnsupportedAppDoesNotMarkTheCompanionUnavailable() {
        val action = DesktopCompanionAction("menu_action", "launch.chatgpt")
        for ((error, expectedMessage) in listOf(
            DeniedProtocolOperation("This app is not allowed to access the network.") to Res.string.msg_this_device_isn_t_allowed_to,
            UnsupportedProtocolOperation("This app was not found on the computer.") to Res.string.msg_that_didn_t_work_on_your,
        )) {
            val failure = companionActionFailure(action, error, connectionAvailable = true)
            assertNull(failure.availabilityError, "Typed operation failures take precedence over transport keyword matching")
            assertText(expectedMessage, failure.feedback.message)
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
        assertText(Res.string.msg_the_computer_did_not_finish_this, failure.feedback.message)
    }

    @Test fun actualTransportTimeoutOrUnavailableCompanionStillBlocksControls() {
        for (error in listOf(
            com.lumina.engine.rust.FfiException("Timed out waiting for 5000 ms", code = "Timeout"),
            UnavailableProtocolOperation("Desktop controls are unavailable."),
        )) {
            val failure = companionActionFailure(DesktopCompanionAction("menu_action", "launch.chatgpt"), error, true)
            assertEquals(failure.feedback.message, failure.availabilityError)
            assertText(Res.string.msg_desktop_controls_are_unavailable_reconnect_to, failure.feedback.message)
        }
    }

    @Test fun aDisconnectedOwnerCannotKeepControlsEnabledBecauseItsLastActionWasOnlyDenied() {
        val failure = companionActionFailure(
            DesktopCompanionAction("menu_action", "launch.chatgpt"),
            DeniedProtocolOperation("This app is not allowed."),
            connectionAvailable = false,
        )
        assertText(Res.string.msg_the_connection_was_interrupted_reconnect_to, failure.availabilityError)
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
        assertText(Res.string.msg_moved_to_workspace, feedback.message, "2")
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
        assertText(
            Res.string.msg_key_sent_to_app,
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
        assertText(
            Res.string.msg_workspace_opened,
            companionActionFeedback(
                DesktopCompanionAction("workspace", "2"),
                snapshot(activeWorkspace = 1),
                snapshot(activeWorkspace = 2),
            ).message,
            "2",
        )
        assertText(
            Res.string.msg_switched_to,
            companionActionFeedback(
                DesktopCompanionAction("focus_window", "0xabc"),
                snapshot(focused = false),
                snapshot(focused = true),
            ).message,
            "Terminal",
        )
    }

    @Test fun confirmedFloatingAndResizeDescribeTheAppliedState() {
        assertText(
            Res.string.msg_floating_enabled_for,
            companionActionFeedback(
                DesktopCompanionAction("floating_window", "0xabc"),
                snapshot(floating = false),
                snapshot(floating = true),
            ).message,
            "Terminal",
        )
        assertText(
            Res.string.msg_resized_to,
            companionActionFeedback(
                DesktopCompanionAction("resize_window", "0xabc@bottom_right@880@680"),
                snapshot(width = 800, height = 600),
                snapshot(width = 880, height = 680),
            ).message,
            "Terminal",
            "880",
            "680",
        )
    }

    @Test fun fullscreenRequiresViewportGeometryAndReportsOnlyAConfirmedToggle() {
        val viewport = DesktopCompanionViewport(0, 0, 1920, 1080)
        assertText(
            Res.string.msg_fullscreen_enabled_for,
            companionActionFeedback(
                DesktopCompanionAction("fullscreen_window", "0xabc"),
                snapshot(width = 800, height = 600, viewport = viewport),
                snapshot(width = 1920, height = 1080, viewport = viewport),
            ).message,
            "Terminal",
        )
        assertText(
            Res.string.msg_desktop_accepted_action,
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
        assertText(
            Res.string.msg_reordered_windows,
            companionActionFeedback(
                DesktopCompanionAction("reorder_window", "0xabc@0xdef@before"),
                snapshot(windows = listOf(sourceBefore, targetBefore)),
                snapshot(windows = listOf(sourceAfter, targetAfter)),
            ).message,
        )
        assertText(
            Res.string.msg_desktop_accepted_action,
            companionActionFeedback(
                DesktopCompanionAction("reorder_window", "0xabc@0xdef@before"),
                snapshot(windows = listOf(sourceBefore, targetBefore)),
                snapshot(windows = listOf(sourceBefore, targetBefore)),
            ).message,
        )
    }

    @Test fun appLaunchNamesTheAppWithoutClaimingItHasOpened() {
        val action = DesktopCompanionAction("menu_action", "apps.chromium")
        val app = DesktopCompanionMenuItem("chromium", label = "Chromium", action = action)
        for ((status, message) in listOf(
            "running" to Res.string.msg_app_open_requested,
            "succeeded" to Res.string.msg_app_open_requested,
        )) {
            val after = snapshot(operation = DesktopCompanionOperation("Launch app", status)).copy(menu = listOf(app))
            val feedback = companionActionFeedback(action, snapshot(), after)
            assertText(message, feedback.message, "Chromium")
            assertTrue(feedback.dismissMenu, "An accepted launch returns to the picture without a persistent progress label")
        }
    }

    @Test fun rejectedAppLaunchKeepsTheMenuOpen() {
        val action = DesktopCompanionAction("menu_action", "apps.chromium")
        val feedback = companionActionFeedback(
            action,
            snapshot(),
            snapshot(operation = DesktopCompanionOperation("Launch app", "failed")),
        )
        assertFalse(feedback.dismissMenu)
        assertTrue(feedback.failed)
    }

    @Test fun failedNonLaunchOperationsUseErrorFeedback() {
        for (status in listOf("failed", "error")) {
            val feedback = companionActionFeedback(
                DesktopCompanionAction("theme", "nord"),
                snapshot(),
                snapshot(operation = DesktopCompanionOperation("Change theme", status)),
            )
            assertTrue(feedback.failed, "Failed operations must use the error appearance and dismissal interval")
            assertFalse(feedback.dismissMenu)
        }
    }

    @Test fun operationFeedbackRequiresAHostReportedOperationState() {
        assertText(
            Res.string.msg_app_launch_requested,
            companionActionFeedback(
                DesktopCompanionAction("menu_action", "apps.terminal"),
                snapshot(),
                snapshot(operation = DesktopCompanionOperation("Launch app", "running")),
            ).message,
        )
        assertText(
            Res.string.msg_desktop_accepted_action,
            companionActionFeedback(
                DesktopCompanionAction("menu_action", "apps.terminal"),
                snapshot(),
                snapshot(),
            ).message,
        )
    }
}
