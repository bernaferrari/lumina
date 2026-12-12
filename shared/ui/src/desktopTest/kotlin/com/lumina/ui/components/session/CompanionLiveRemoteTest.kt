package com.lumina.ui.components.session

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import com.lumina.domain.model.ConnectionStatus
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.DesktopCompanionViewport
import com.lumina.engine.protocol.DesktopCompanionWindow
import com.lumina.engine.sunshine.SunshineStreamPhase
import com.lumina.engine.sunshine.SunshineStreamState
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_input_couldn_t_reach_the_computer
import com.lumina.ui.res.msg_input_outcome_uncertain
import com.lumina.ui.res.msg_sunshine_could_not_be_reached
import com.lumina.ui.res.session_details
import com.lumina.ui.res.session_exit_session
import com.lumina.ui.res.session_fit_focused_window
import com.lumina.ui.res.session_go_live
import com.lumina.ui.res.session_pair_with_sunshine
import com.lumina.ui.res.session_reconnect
import com.lumina.ui.res.sui_video_off_body_sunshine
import com.lumina.ui.res.ui_dismiss_input_interruption_notice_928648
import com.lumina.ui.res.ui_preview_324b13
import com.lumina.ui.res.ui_remote_input_was_interrupted_c105bc
import com.lumina.ui.res.ui_retry_connection_eccee4
import com.lumina.ui.res.ui_video_is_off_78d58e
import com.lumina.ui.res.ux_screen_setup
import com.lumina.ui.res.ux_start_pairing
import com.lumina.ui.testing.l10n
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
class CompanionLiveRemoteTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun SemanticsNode.hasText(value: String) = config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true

    @Test fun keyboardCanFitTheFocusedWindowOnTheNativePicture() {
        val snapshot = DesktopCompanionSnapshot(
            schema = 1,
            supported = true,
            videoEnabled = true,
            workspaceViewport = DesktopCompanionViewport(0, 0, 1920, 1080),
            windows = listOf(
                DesktopCompanionWindow(
                    "editor", "Editor", "nvim", 1, focused = true,
                    x = 960, y = 0, width = 960, height = 1080,
                ),
            ),
        )
        val keyboardRequest = androidx.compose.runtime.mutableIntStateOf(0)
        var zoom = 0f
        var panX = 0f
        val scene = ImageComposeScene(400, 800, Density(1f)) {
            LuminaTheme {
                CompanionLiveRemote(
                    snapshot = snapshot, enabled = true, invoke = {}, controller = null, stream = SunshineStreamState(),
                    videoWanted = true, literalInputEnabled = true, paired = true, pairing = false, pairingPin = null,
                    host = "desk", error = null, onRetry = {}, onPair = {}, onCancelPair = {},
                    mode = SunshinePointerMode.Trackpad, fitRequest = 0, phoneBar = true,
                    keyboardRequest = keyboardRequest.intValue,
                    nativeVideo = NativeDeckVideo(
                        enabled = true, changing = false, live = true, connected = true, error = null,
                        width = 1920, height = 1080, touchMode = false, audioSupported = false, audioEnabled = false,
                        onEnabledChange = {}, onTouchModeChange = {}, onFit = {}, onToggleAudio = {}, surface = {},
                        onFitWindow = { scale, x, _ ->
                            zoom = scale
                            panX = x
                        },
                    ),
                )
            }
        }
        try {
            scene.render(0)
            keyboardRequest.intValue++
            repeat(12) {
                Snapshot.sendApplyNotifications()
                scene.render((it + 1) * 30_000_000L)
            }
            scene.nodes().single {
                it.hasText(l10n(Res.string.session_fit_focused_window)) && it.config.getOrNull(SemanticsActions.OnClick) != null
            }.config[SemanticsActions.OnClick].action!!.invoke()
            assertTrue(zoom > 1f)
            assertTrue(panX < 0f)
        } finally {
            scene.close()
        }
    }

    @Test fun interruptedNativeVideoCanExitAndOnlyOffersRetryWhenAnAttemptIsNotRunning() {
        for (status in listOf(
            ConnectionStatus.DISCONNECTED,
            ConnectionStatus.ERROR,
            ConnectionStatus.RECONNECTING,
            ConnectionStatus.CONNECTING,
            ConnectionStatus.NEGOTIATING,
        )) {
            var leaves = 0
            var retries = 0
            val scene = ImageComposeScene(1280, 720, Density(1f)) {
                LuminaTheme {
                    CompanionLiveRemote(
                        snapshot = DesktopCompanionSnapshot(schema = 1, supported = true, videoEnabled = true),
                        enabled = false, invoke = {}, controller = null, stream = SunshineStreamState(),
                        videoWanted = true, literalInputEnabled = false,
                        paired = true, pairing = false, pairingPin = null, host = "omarchy", error = null,
                        onRetry = { retries++ }, onLeave = { leaves++ }, onPair = {}, onCancelPair = {},
                        mode = SunshinePointerMode.Trackpad, fitRequest = 0,
                        nativeVideo = NativeDeckVideo(
                            enabled = true, changing = false, live = false, connected = false, error = null,
                            connectionStatus = status,
                            width = 1920, height = 1080, touchMode = false, audioSupported = false, audioEnabled = false,
                            onEnabledChange = {}, onTouchModeChange = {}, onFit = {}, onToggleAudio = {}, surface = {},
                        ),
                    )
                }
            }
            try {
                scene.render()
                val retryVisible = scene.nodes().any { it.hasText(l10n(Res.string.session_reconnect)) }
                assertEquals(
                    status == ConnectionStatus.DISCONNECTED || status == ConnectionStatus.ERROR,
                    retryVisible,
                    "An active connection attempt must not offer another Reconnect: $status",
                )
                scene.nodes().single {
                    it.hasText(l10n(Res.string.session_exit_session)) && it.config.getOrNull(SemanticsActions.OnClick) != null
                }.config[SemanticsActions.OnClick].action!!.invoke()
                assertEquals(1, leaves)
                assertEquals(0, retries)
            } finally {
                scene.close()
            }
        }
    }

    @Test fun nativeRecoveryShowsTheOwnedReasonAndAutomaticRetryCountdown() {
        for (status in listOf(ConnectionStatus.ERROR, ConnectionStatus.RECONNECTING)) {
            val detail = if (status == ConnectionStatus.ERROR) {
                "Permission to share this screen was removed."
            } else {
                "Connection interrupted. Trying again (try 2 of 5) in 4s…"
            }
            val scene = ImageComposeScene(1280, 720, Density(1f)) {
                LuminaTheme {
                    CompanionLiveRemote(
                        snapshot = DesktopCompanionSnapshot(schema = 1, supported = true, videoEnabled = true),
                        enabled = false, invoke = {}, controller = null, stream = SunshineStreamState(),
                        videoWanted = true, literalInputEnabled = false,
                        paired = true, pairing = false, pairingPin = null, host = "omarchy", error = null,
                        onRetry = {}, onLeave = {}, onPair = {}, onCancelPair = {},
                        mode = SunshinePointerMode.Trackpad, fitRequest = 0,
                        nativeVideo = NativeDeckVideo(
                            enabled = true, changing = false, live = false, connected = false,
                            error = "Older video error", connectionStatus = status, connectionMessage = detail,
                            width = 1920, height = 1080, touchMode = false, audioSupported = false, audioEnabled = false,
                            onEnabledChange = {}, onTouchModeChange = {}, onFit = {}, onToggleAudio = {}, surface = {},
                        ),
                    )
                }
            }
            try {
                scene.render()
                assertTrue(scene.nodes().any { it.hasText(detail) })
                assertFalse(scene.nodes().any { it.hasText("Older video error") })
                assertEquals(
                    status == ConnectionStatus.ERROR,
                    scene.nodes().any {
                        it.hasText(l10n(Res.string.session_reconnect))
                    },
                )
            } finally {
                scene.close()
            }
        }
    }

    @Test fun sunshineOnlyFailureAndStallCanLeaveWithoutDisconnectingHealthyCompanionControls() {
        for (videoOnly in listOf(false, true)) {
            for (stalled in listOf(false, true)) {
                var leaves = 0
                val scene = ImageComposeScene(1280, 720, Density(1f)) {
                    LuminaTheme {
                        CompanionLiveRemote(
                            snapshot = DesktopCompanionSnapshot(schema = 1, supported = !videoOnly, videoEnabled = true),
                            enabled = !videoOnly, invoke = {}, controller = null,
                            stream = SunshineStreamState(
                                phase = if (stalled) SunshineStreamPhase.STREAMING else SunshineStreamPhase.FAILED,
                            ),
                            videoWanted = true, literalInputEnabled = false,
                            paired = true, pairing = false, pairingPin = null, host = "omarchy", error = null,
                            onRetry = {}, onLeave = { leaves++ }, onPair = {}, onCancelPair = {},
                            mode = SunshinePointerMode.Trackpad, fitRequest = 0,
                            videoOnly = videoOnly, videoStalled = stalled, onRetryVideo = {},
                        )
                    }
                }
                try {
                    scene.render()
                    val leave = scene.nodes().singleOrNull {
                        it.hasText(l10n(Res.string.session_exit_session)) &&
                            it.config.getOrNull(SemanticsActions.OnClick) != null
                    }
                    if (videoOnly) {
                        assertNotNull(leave).config[SemanticsActions.OnClick].action!!.invoke()
                        assertEquals(1, leaves)
                    } else {
                        assertNull(leave, "A failed video stream does not end healthy companion controls")
                    }
                } finally {
                    scene.close()
                }
            }
        }
    }

    @Test fun failedUnpairedVideoStillOffersPairingInsteadOfDeadEndRetry() {
        var pairingRequests = 0
        val scene = ImageComposeScene(390, 844, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                CompanionLiveRemote(
                    snapshot = DesktopCompanionSnapshot(schema = 1, supported = true, videoEnabled = true), enabled = true,
                    literalInputEnabled = true,
                    invoke = {}, controller = null,
                    stream = SunshineStreamState(phase = SunshineStreamPhase.FAILED),
                    videoWanted = true, paired = false, pairing = false, pairingPin = null,
                    host = "computer.local", error = "Pair Sunshine before starting screen sharing.",
                    onRetry = {}, onPair = { pairingRequests++ }, onCancelPair = {}, mode = SunshinePointerMode.Trackpad, fitRequest = 0,
                )
            }
        }
        try {
            scene.render()
            val pair = scene.nodes().single {
                it.hasText(l10n(Res.string.ux_screen_setup)) &&
                    it.config.getOrNull(SemanticsActions.OnClick) != null
            }
            pair.config[SemanticsActions.OnClick].action!!.invoke()
            Snapshot.sendApplyNotifications()
            scene.render()
            scene.nodes().single { it.hasText(l10n(Res.string.ux_start_pairing)) && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            assertEquals(1, pairingRequests)
            assertFalse(
                scene.nodes().any {
                    it.hasText(l10n(Res.string.session_go_live)) || it.hasText(l10n(Res.string.ui_preview_324b13))
                },
            )
        } finally {
            scene.close()
        }
    }

    @Test fun unreachableSunshineHostShowsReachabilityErrorAndRetryInsteadOfPairing() {
        var retries = 0
        val scene = ImageComposeScene(390, 844, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                CompanionLiveRemote(
                    snapshot = DesktopCompanionSnapshot(schema = 1, supported = false, videoEnabled = true), enabled = false,
                    literalInputEnabled = false,
                    invoke = {}, controller = null,
                    stream = SunshineStreamState(phase = SunshineStreamPhase.FAILED),
                    videoWanted = true, paired = false, pairing = false, pairingPin = null,
                    host = "omarchy", error = "Sunshine could not be reached.",
                    onRetry = { retries++ }, onPair = {}, onCancelPair = {}, mode = SunshinePointerMode.Trackpad, fitRequest = 0,
                    videoOnly = true,
                )
            }
        }
        try {
            scene.render()
            assertTrue(scene.nodes().any { it.hasText(l10n(Res.string.msg_sunshine_could_not_be_reached)) })
            assertFalse(scene.nodes().any { it.hasText(l10n(Res.string.session_pair_with_sunshine)) })
            scene.nodes().single {
                it.hasText(l10n(Res.string.ui_retry_connection_eccee4)) &&
                    it.config.getOrNull(SemanticsActions.OnClick) != null
            }
                .config[SemanticsActions.OnClick].action!!.invoke()
            assertEquals(1, retries)
        } finally {
            scene.close()
        }
    }

    @Test fun videoOffNeverPromisesCompanionActionsASunshineOnlyHostCannotTake() {
        val scene = ImageComposeScene(390, 844, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                CompanionLiveRemote(
                    snapshot = DesktopCompanionSnapshot(schema = 1, supported = false, videoEnabled = true), enabled = false,
                    literalInputEnabled = true,
                    invoke = {}, controller = null,
                    stream = SunshineStreamState(),
                    videoWanted = false, paired = true, pairing = false, pairingPin = null,
                    host = "computer.local", error = null,
                    onRetry = {}, onPair = {}, onCancelPair = {}, mode = SunshinePointerMode.Trackpad, fitRequest = 0,
                    videoOnly = true,
                )
            }
        }
        try {
            scene.render()
            assertTrue(scene.nodes().any { it.hasText(l10n(Res.string.ui_video_is_off_78d58e)) })
            assertTrue(scene.nodes().any { it.hasText(l10n(Res.string.sui_video_off_body_sunshine)) })
            assertFalse(scene.nodes().any { it.hasText("You can still switch windows and use desktop actions.") })
        } finally {
            scene.close()
        }
    }

    @Test fun repeatedInputInterruptionsSurfaceOneDismissibleLineWithDetails() {
        val interruption = com.lumina.ui.viewmodel.session.LiteralInputInterruption(
            failures = 3,
            lastReason = uiText(Res.string.msg_input_couldn_t_reach_the_computer, verbatim("broken pipe")),
            details = listOf(
                uiText(Res.string.msg_input_couldn_t_reach_the_computer, verbatim("broken pipe")),
                uiText(Res.string.msg_input_outcome_uncertain, 1, 2, verbatim("broken pipe")),
                uiText(Res.string.msg_input_couldn_t_reach_the_computer, verbatim("broken pipe")),
            ),
        )
        var dismissed = 0
        val scene = ImageComposeScene(390, 844, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                CompanionLiveRemote(
                    snapshot = DesktopCompanionSnapshot(schema = 1, supported = true, videoEnabled = true), enabled = true,
                    literalInputEnabled = true,
                    invoke = {}, controller = null,
                    stream = SunshineStreamState(),
                    videoWanted = true, paired = true, pairing = false, pairingPin = null,
                    host = "computer.local", error = null,
                    onRetry = {}, onPair = {}, onCancelPair = {}, mode = SunshinePointerMode.Trackpad, fitRequest = 0,
                    inputInterruption = interruption,
                    onDismissInputInterruption = { dismissed++ },
                )
            }
        }
        try {
            scene.render()
            Snapshot.sendApplyNotifications()
            // ONE state line — not a stack of toasts.
            assertEquals(
                1,
                scene.nodes().count { it.hasText(l10n(Res.string.ui_remote_input_was_interrupted_c105bc)) },
            )
            // Per-batch diagnostics live behind Details (exact text nodes).
            assertFalse(
                scene.nodes().any { it.hasText(l10n(Res.string.msg_input_couldn_t_reach_the_computer, "broken pipe")) },
            )
            scene.nodes().single { it.hasText(l10n(Res.string.session_details)) && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            // AnimatedVisibility needs a few frames to compose the details.
            Snapshot.sendApplyNotifications()
            // Keep the scene's clock monotonic from its initial zero frame.
            repeat(4) { scene.render((it + 1) * 16_666_667L) }
            assertTrue(scene.nodes().any { it.hasText("3 interrupted input batches") })
            assertTrue(
                scene.nodes().any {
                    it.hasText(
                        "Input outcome is uncertain: 1 of 2 events may have applied (broken pipe). Nothing was re-sent automatically.",
                    )
                },
            )

            // Dismissing is the user's call.
            scene.nodes().single {
                it.config.getOrNull(
                    SemanticsProperties.ContentDescription,
                )?.contains(l10n(Res.string.ui_dismiss_input_interruption_notice_928648)) ==
                    true
            }.config[SemanticsActions.OnClick].action!!.invoke()
            scene.render(5 * 16_666_667L)
            assertEquals(1, dismissed)
        } finally {
            scene.close()
        }
    }
}
