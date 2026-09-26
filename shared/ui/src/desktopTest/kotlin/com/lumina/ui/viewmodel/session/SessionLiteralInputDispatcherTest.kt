package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.RemoteDisplay
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.TransportType
import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.ClipboardPayload
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.DesktopCompanionVirtualDisplay
import com.lumina.engine.protocol.FileTransferHandle
import com.lumina.engine.protocol.FileTransferRequest
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.VideoFrame
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.engine.sunshine.SunshineStreamPhase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The session-owned literal input dispatcher: every literal batch — keys,
 * gestures, chords, accessories — enters here and the route is chosen ONCE PER
 * BATCH from live state. A live Sunshine stream carries the batch on its own
 * connection; otherwise the whole batch maps through the literal mapper onto
 * the session engine; with neither route alive the dispatch fails explicitly.
 */
class SessionLiteralInputDispatcherTest {
    private class RecordingProtocolEngine : ProtocolEngine {
        val sent = mutableListOf<InputEvent>()
        var sendError: Throwable? = null

        override val transport: TransportType = TransportType.QUIC
        override val isConnected: Boolean = true

        override suspend fun connect(session: NegotiatedSession): Result<Unit> = Result.success(Unit)
        override suspend fun disconnect(): Result<Unit> = Result.success(Unit)
        override fun observeVideoFrames(): Flow<VideoFrame> = emptyFlow()
        override fun observeMetrics(): Flow<StreamMetrics> = emptyFlow()

        override suspend fun sendInputEvent(event: InputEvent): Result<Unit> {
            sendError?.let { return Result.failure(it) }
            sent += event
            return Result.success(Unit)
        }

        override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> = Result.success(Unit)
        override suspend fun requestFileTransfer(request: FileTransferRequest): Result<FileTransferHandle> =
            Result.success(FileTransferHandle(id = "test", totalBytes = 0))

        override suspend fun startAudio(): Result<Unit> = Result.success(Unit)
        override suspend fun stopAudio(): Result<Unit> = Result.success(Unit)
        override suspend fun sendAudioFrame(frame: AudioFrame): Result<Unit> = Result.success(Unit)
    }

    private class Fixture(enginePresent: Boolean = true) {
        val sunshine = mutableListOf<List<SunshineInputEvent>>()
        val engine = RecordingProtocolEngine()
        val phase = MutableStateFlow(SunshineStreamPhase.IDLE)
        val dispatcher = SessionLiteralInputDispatcher(
            sunshinePhase = { phase.value },
            sendOverSunshineStream = { sunshine += it },
            activeEngine = { if (enginePresent) engine else null },
        )
    }

    @Test fun aStreamingSessionCarriesEachBatchWholeOnTheSunshineRoute() = runTest {
        val fixture = Fixture()
        fixture.phase.value = SunshineStreamPhase.STREAMING
        val chord = listOf(
            SunshineInputEvent.Key(0x11, true),
            SunshineInputEvent.Key(0x0D, true),
            SunshineInputEvent.Key(0x0D, false),
            SunshineInputEvent.Key(0x11, false),
        )

        val dispatch = fixture.dispatcher.dispatch(chord)

        assertEquals(LiteralInputDispatch.Sent(LiteralInputRoute.SUNSHINE_STREAM), dispatch)
        assertEquals(listOf<List<SunshineInputEvent>>(chord), fixture.sunshine, "the batch lands on exactly one sink, whole and unsplit")
        assertTrue(fixture.engine.sent.isEmpty(), "the session engine is not touched while the stream carries input")
    }

    /**
     * Held-key handoff: a key pressed while streaming releases after the video
     * stopped. Each side lands whole on exactly one sink — the release is never
     * lost to the route change, duplicated, or left stuck.
     */
    @Test fun aHeldKeyHandsOffBetweenTransportsWithoutLosingOrDuplicatingItsRelease() = runTest {
        val fixture = Fixture()

        // Key down while streaming: rides the Sunshine connection.
        fixture.phase.value = SunshineStreamPhase.STREAMING
        fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Key(0x41, true)))

        // Video goes off mid-press; the release rides the session engine.
        fixture.phase.value = SunshineStreamPhase.IDLE
        fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Key(0x41, false)))

        // Video returns; the next chord rides the stream again.
        fixture.phase.value = SunshineStreamPhase.STREAMING
        fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Key(0x42, true), SunshineInputEvent.Key(0x42, false)))

        assertEquals(
            listOf<List<SunshineInputEvent>>(
                listOf(SunshineInputEvent.Key(0x41, true)),
                listOf(SunshineInputEvent.Key(0x42, true), SunshineInputEvent.Key(0x42, false)),
            ),
            fixture.sunshine,
        )
        assertEquals(listOf<InputEvent>(InputEvent.Key(0x41, false)), fixture.engine.sent)

        // Both releases reached a sink exactly once: no duplicate press, no stuck key.
        val keyDowns = fixture.sunshine.flatten().count { it is SunshineInputEvent.Key && it.keyCode == 0x41 && it.pressed }
        val keyUps = fixture.sunshine.flatten().count { it is SunshineInputEvent.Key && it.keyCode == 0x41 && !it.pressed } +
            fixture.engine.sent.count { it is InputEvent.Key && it.keyCode == 0x41 && !it.pressed }
        assertEquals(1, keyDowns)
        assertEquals(1, keyUps)
    }

    @Test fun aThreeEventChordLandsOnExactlyOneSinkEvenAcrossARouteChange() = runTest {
        val fixture = Fixture()
        fixture.phase.value = SunshineStreamPhase.STREAMING
        val chord = listOf(
            SunshineInputEvent.Key(0x11, true),
            SunshineInputEvent.Key(0x0D, true),
            SunshineInputEvent.Key(0x0D, false),
        )
        fixture.dispatcher.dispatch(chord)
        assertEquals(listOf<List<SunshineInputEvent>>(chord), fixture.sunshine)
        assertTrue(fixture.engine.sent.isEmpty())
    }

    @Test fun noStreamAndNoEngineFailsExplicitlyInsteadOfReportingQuietSuccess() = runTest {
        val fixture = Fixture(enginePresent = false)

        val dispatch = fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Key(0x0D, true)))

        assertEquals(LiteralInputDispatch.Failed(NO_LITERAL_INPUT_ROUTE_REASON), dispatch)
        assertTrue(fixture.sunshine.isEmpty(), "nothing is sent anywhere when no route is alive")
    }

    @Test fun theSessionRouteMapsBatchesThroughTheLiteralMapperWithLiveGeometry() = runTest {
        val fixture = Fixture()
        val engineFrame = LiteralInputReferenceSize(1280, 720)

        val first = fixture.dispatcher.dispatch(
            listOf(SunshineInputEvent.MoveAbsolute(0.5f, 0.5f)),
            referenceSize = engineFrame,
        )
        assertEquals(LiteralInputDispatch.Sent(LiteralInputRoute.SESSION_CONNECTION), first)
        assertEquals(listOf<InputEvent>(InputEvent.MouseMove(640, 360)), fixture.engine.sent)

        // Fractional accumulation survives the dispatcher's mapper.
        fixture.dispatcher.dispatch(listOf(SunshineInputEvent.MoveRelative(0.5f, 0f)), referenceSize = engineFrame)
        fixture.dispatcher.dispatch(listOf(SunshineInputEvent.MoveRelative(0.5f, 0f)), referenceSize = engineFrame)
        assertEquals(
            InputEvent.MouseMove(641, 360),
            fixture.engine.sent.last(),
            "two +0.5 px moves accumulate to one whole pixel",
        )

        // A geometry change re-initializes the tracked cursor at the new center.
        fixture.dispatcher.dispatch(
            listOf(SunshineInputEvent.MoveRelative(0f, 0f)),
            referenceSize = LiteralInputReferenceSize(1920, 1080),
        )
        assertEquals(InputEvent.MouseMove(960, 540), fixture.engine.sent.last())
    }

    @Test fun anEngineSendFailureFailsTheDispatchWithTheTransportReason() = runTest {
        val fixture = Fixture()
        fixture.engine.sendError = IllegalStateException("broken pipe")

        val dispatch = fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Key(0x0D, true)))

        assertEquals(LiteralInputDispatch.Failed("broken pipe"), dispatch)
    }

    // ── Reference geometry resolution ──────────────────────────────────────────

    private val companionDisplay = DesktopCompanionSnapshot(
        schema = 1,
        supported = true,
        videoEnabled = true,
        virtualDisplay = DesktopCompanionVirtualDisplay(name = "Lumina virtual", width = 1024, height = 768),
    )

    @Test fun referenceGeometryPrefersTheCompanionVirtualDisplayOverEverythingElse() {
        val displays = listOf(RemoteDisplay(index = 0, width = 3840, height = 2160, name = "HDMI-0", primary = true))
        val resolved = literalInputReferenceSize(companionDisplay, displays, selectedDisplayIndex = 0)
        assertEquals(LiteralInputReferenceSize(1024, 768), resolved)
    }

    @Test fun referenceGeometryUsesTheSelectedEngineDisplay() {
        val displays = listOf(
            RemoteDisplay(index = 1, width = 1280, height = 720, name = "DP-1"),
            RemoteDisplay(index = 0, width = 1920, height = 1080, name = "HDMI-0", primary = true),
        )
        assertEquals(
            LiteralInputReferenceSize(1280, 720),
            literalInputReferenceSize(null, displays, selectedDisplayIndex = 1),
            "the selected display wins over the primary",
        )
    }

    @Test fun referenceGeometryFallsBackToPrimaryWhenTheSelectionDisappearsAndToDefaultWhenNothingIsKnown() {
        val displays = listOf(
            RemoteDisplay(index = 1, width = 1280, height = 720, name = "DP-1"),
            RemoteDisplay(index = 0, width = 1920, height = 1080, name = "HDMI-0", primary = true),
        )
        assertEquals(
            LiteralInputReferenceSize(1920, 1080),
            literalInputReferenceSize(null, displays, selectedDisplayIndex = 7),
            "a vanished selection falls back to the primary display",
        )
        assertEquals(
            LiteralInputReferenceSize(1280, 720),
            literalInputReferenceSize(null, listOf(displays[0]), selectedDisplayIndex = 7),
            "without a primary, the first positive display is used",
        )
        assertEquals(
            LiteralInputReferenceSize(SESSION_INPUT_REFERENCE_WIDTH, SESSION_INPUT_REFERENCE_HEIGHT),
            literalInputReferenceSize(null, emptyList(), selectedDisplayIndex = 0),
            "nothing known: the documented 1920×1080 default frame",
        )
        assertEquals(
            LiteralInputReferenceSize(SESSION_INPUT_REFERENCE_WIDTH, SESSION_INPUT_REFERENCE_HEIGHT),
            literalInputReferenceSize(null, listOf(RemoteDisplay(0, 0, 0, "broken")), selectedDisplayIndex = 0),
            "degenerate display entries are not geometry",
        )
    }
}
