package com.lumina.ui.components.session

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.engine.sunshine.SunshineStreamState
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Video-free literal input journeys (RVW-DD): a companion session with the
 * video stopped still clicks and types over the authenticated session
 * connection — the actual gate and dispatcher the remote calls — with no video
 * session started. A Sunshine-only session keeps its documented dependency:
 * its input rides its own live stream.
 */
@OptIn(ExperimentalComposeUiApi::class)
class LiteralInputJourneyTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun SemanticsNode.hasText(value: String) = config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true
    private fun ImageComposeScene.draw() {
        Snapshot.sendApplyNotifications()
        // A few frames let viewport-driven modifiers (the gesture layer's size
        // keys) restart before the test drives pointer input.
        repeat(4) { render(System.nanoTime() + it * 16_000_000L) }
    }

    @Test fun companionVideoOffClickAndKeypressReachTheSessionConnectionWithoutStartingVideo() {
        val sessionBatches = mutableListOf<List<SunshineInputEvent>>()
        var videoStartAttempts = 0
        val scene = ImageComposeScene(390, 844, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                CompanionLiveRemote(
                    snapshot = DesktopCompanionSnapshot(schema = 1, supported = true, videoEnabled = true), enabled = true,
                    literalInputEnabled = true,
                    sessionInputAvailable = true,
                    onSessionInput = { sessionBatches += it },
                    invoke = {}, controller = null,
                    stream = SunshineStreamState(),
                    videoWanted = false, paired = true, pairing = false, pairingPin = null,
                    host = "computer.local", error = null,
                    onRetry = { videoStartAttempts++ }, onPair = { videoStartAttempts++ }, onCancelPair = {},
                    onEnableVideo = { videoStartAttempts++ },
                    mode = SunshinePointerMode.Touch, fitRequest = 0,
                )
            }
        }
        try {
            scene.draw()
            // The click: a touch tap inside the video's mapped band (the default
            // 16:9 frame letterboxes a tall box), away from its centered
            // turn-video-on button, rides the session connection.
            val video = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Remote desktop video") == true
            }
            val bounds = video.boundsInRoot
            val videoAspect = 1280f / 720f
            val mappedHeight = if (bounds.width / bounds.height < videoAspect) bounds.width / videoAspect else bounds.height
            val tap = Offset(bounds.center.x, bounds.center.y - mappedHeight / 4f)
            scene.sendPointerEvent(PointerEventType.Press, tap, type = PointerType.Touch, timeMillis = 100)
            scene.render(100_000_000L)
            scene.sendPointerEvent(PointerEventType.Move, tap + Offset(20f, 20f), type = PointerType.Touch, timeMillis = 130)
            scene.render(130_000_000L)
            scene.sendPointerEvent(PointerEventType.Release, tap + Offset(20f, 20f), type = PointerType.Touch, timeMillis = 180)
            scene.render(180_000_000L)
            Snapshot.sendApplyNotifications()
            scene.render(System.nanoTime())
            val tapped = sessionBatches.flatten()
            assertTrue(
                tapped.any { it is SunshineInputEvent.MoveAbsolute },
                "A video-off tap still moves the host pointer over the session connection",
            )
            assertTrue(
                tapped.any { it is SunshineInputEvent.Button && it.pressed } &&
                    tapped.any { it is SunshineInputEvent.Button && !it.pressed },
                "A video-off tap still clicks on the host over the session connection",
            )

            // The keypress: open the keyboard, press the Enter accessory.
            scene.nodes().single { it.hasText("Keyboard") && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()
            scene.nodes().single { it.hasText("↵") && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()
            assertEquals(
                listOf(listOf(SunshineInputEvent.Key(0x0D, true), SunshineInputEvent.Key(0x0D, false))),
                sessionBatches.dropWhile { it.firstOrNull() !is SunshineInputEvent.Key },
                "The keypress travels the session connection as one balanced chord",
            )

            // No video path was ever attempted for input: no retry, no pair, no enable.
            assertEquals(0, videoStartAttempts)
        } finally {
            scene.close()
        }
    }

    @Test fun sunshineOnlyStreamingInputRidesTheSunshineStreamSink() {
        val gate = streamKeyboardGate(
            sessionInputEnabled = true,
            companionConnectionAvailable = false,
            controllerAvailable = true,
            streamLive = true,
        )
        assertEquals(StreamKeyboardRoute.SUNSHINE_STREAM, gate.route)
        val sunshine = mutableListOf<List<SunshineInputEvent>>()
        val session = mutableListOf<List<SunshineInputEvent>>()
        literalInputSink(gate, sunshineStream = sunshine::add, sessionConnection = session::add)(
            listOf(SunshineInputEvent.MoveAbsolute(0.5f, 0.5f), SunshineInputEvent.Button(0, true)),
        )
        assertEquals(1, sunshine.size, "A streaming Sunshine-only session delivers input on its own connection")
        assertTrue(session.isEmpty(), "The session connection is not touched while the stream carries input")
    }

    @Test fun videoOffPermissionLossDropsInputWithAReasonInsteadOfSendingBlind() {
        // Permission loss withdraws the session route; the gate must say why and
        // the dispatcher must drop the batch into no sink.
        val revoked = streamKeyboardGate(
            sessionInputEnabled = true,
            companionConnectionAvailable = false,
            controllerAvailable = true,
            streamLive = false,
        )
        assertFalse(revoked.enabled)
        assertEquals(StreamKeyboardUnavailableReason.VideoNotStreaming, revoked.unavailableReason)

        val watchOnly = streamKeyboardGate(
            sessionInputEnabled = false,
            companionConnectionAvailable = false,
            controllerAvailable = true,
            streamLive = false,
            unavailableReason = "View-only mode. Desktop input is disabled.",
        )
        assertFalse(watchOnly.enabled)
        assertEquals(StreamKeyboardUnavailableReason.DesktopInputDisabled, watchOnly.unavailableReason)
        assertEquals("View-only mode. Desktop input is disabled.", watchOnly.customUnavailableReason)

        val delivered = mutableListOf<List<SunshineInputEvent>>()
        listOf(revoked, watchOnly).forEach { gate ->
            literalInputSink(gate, sunshineStream = delivered::add, sessionConnection = delivered::add)(
                listOf(SunshineInputEvent.Key(0x0D, true)),
            )
        }
        assertTrue(delivered.isEmpty(), "An unavailable gate drops input with its reason; it never sends blind")
    }
}
