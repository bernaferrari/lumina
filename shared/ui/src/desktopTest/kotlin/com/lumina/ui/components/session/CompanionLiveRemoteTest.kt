package com.lumina.ui.components.session

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.sunshine.SunshineStreamPhase
import com.lumina.engine.sunshine.SunshineStreamState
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
}
