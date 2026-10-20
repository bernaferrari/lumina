package com.lumina.ui.components.session

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.sunshine.SunshineStreamPhase
import com.lumina.engine.sunshine.SunshineStreamState
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_input_couldn_t_reach_the_computer
import com.lumina.ui.res.msg_input_outcome_uncertain
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
class CompanionLiveRemoteTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun SemanticsNode.hasText(value: String) = config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true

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
            val pair = scene.nodes().single { it.hasText("Set up screen viewing") && it.config.getOrNull(SemanticsActions.OnClick) != null }
            pair.config[SemanticsActions.OnClick].action!!.invoke()
            Snapshot.sendApplyNotifications()
            scene.render()
            scene.nodes().single { it.hasText("Create pairing PIN") && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            assertEquals(1, pairingRequests)
            assertFalse(scene.nodes().any { it.hasText("Go live") || it.hasText("Preview") })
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
            assertTrue(scene.nodes().any { it.hasText("Sunshine could not be reached.") })
            assertFalse(scene.nodes().any { it.hasText("Pair with Sunshine") })
            scene.nodes().single { it.hasText("Retry connection") && it.config.getOrNull(SemanticsActions.OnClick) != null }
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
            assertTrue(scene.nodes().any { it.hasText("Video is off") })
            assertTrue(scene.nodes().any { it.hasText("Turn video back on to see and control this computer.") })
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
                scene.nodes().count { it.hasText("Remote input was interrupted") },
            )
            // Per-batch diagnostics live behind Details (exact text nodes).
            assertFalse(
                scene.nodes().any { it.hasText("Input couldn’t reach the computer: broken pipe") },
            )
            scene.nodes().single { it.hasText("Details") && it.config.getOrNull(SemanticsActions.OnClick) != null }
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
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Dismiss input interruption notice") == true
            }.config[SemanticsActions.OnClick].action!!.invoke()
            scene.render(5 * 16_666_667L)
            assertEquals(1, dismissed)
        } finally {
            scene.close()
        }
    }
}
