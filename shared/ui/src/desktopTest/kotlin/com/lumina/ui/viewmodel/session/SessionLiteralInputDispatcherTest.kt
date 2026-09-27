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

    private class Fixture(engineAlive: Boolean = true) {
        val sunshine = mutableListOf<List<SunshineInputEvent>>()
        val engine = RecordingProtocolEngine()
        val phase = MutableStateFlow(SunshineStreamPhase.IDLE)
        var enginePresent = engineAlive
        val handoffs = mutableListOf<HeldStateHandoff>()
        val dispatcher = SessionLiteralInputDispatcher(
            sunshinePhase = { phase.value },
            sendOverSunshineStream = { sunshine += it },
            activeEngine = { if (enginePresent) engine else null },
            heldStateHandoff = { handoffs += it },
        )

        /** Sunshine-sink ledger: presses/releases this route actually received. */
        fun sunshineKeyPresses(code: Int) = sunshine.flatten().count { it is SunshineInputEvent.Key && it.keyCode == code && it.pressed }

        fun sunshineKeyReleases(code: Int) = sunshine.flatten().count { it is SunshineInputEvent.Key && it.keyCode == code && !it.pressed }

        fun sunshineButtonPresses(button: Int) = sunshine.flatten().count {
            it is SunshineInputEvent.Button &&
                it.button == button &&
                it.pressed
        }

        fun sunshineButtonReleases(button: Int) = sunshine.flatten().count {
            it is SunshineInputEvent.Button &&
                it.button == button &&
                !it.pressed
        }

        /** Engine-sink ledger: presses/releases the session route actually received. */
        fun engineKeyPresses(code: Int) = engine.sent.count { it is InputEvent.Key && it.keyCode == code && it.pressed }

        fun engineKeyReleases(code: Int) = engine.sent.count { it is InputEvent.Key && it.keyCode == code && !it.pressed }

        fun engineButtonPresses(button: Int) = engine.sent.count { it is InputEvent.MouseButton && it.button == button && it.pressed }

        fun engineButtonReleases(button: Int) = engine.sent.count { it is InputEvent.MouseButton && it.button == button && !it.pressed }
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
     * Scenario 1 — Sunshine → engine: a key pressed while streaming is
     * released BY SUNSHINE when the route changes. The synthesized release
     * goes to the Sunshine route (its teardown also raises held input once
     * the connection closes), the engine ledger never sees an unpaired
     * release, and the handoff is reported unconfirmed because the stream
     * had already stopped.
     */
    @Test fun aKeyHeldOnSunshineIsReleasedOnSunshineWhenTheRouteChangesAndTheEngineLedgerStaysClean() = runTest {
        val fixture = Fixture()

        fixture.phase.value = SunshineStreamPhase.STREAMING
        fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Key(0x41, true)))

        fixture.phase.value = SunshineStreamPhase.IDLE
        val dispatch = fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Key(0x41, false)))

        assertEquals(LiteralInputDispatch.Sent(LiteralInputRoute.SESSION_CONNECTION), dispatch)
        assertEquals(1, fixture.sunshineKeyPresses(0x41), "the press landed on Sunshine")
        assertEquals(1, fixture.sunshineKeyReleases(0x41), "SUNSHINE's ledger got the synthesized release")
        assertEquals(0, fixture.engineKeyReleases(0x41), "the engine ledger never sees an unpaired release")
        assertTrue(fixture.engine.sent.isEmpty(), "the swallowed release produces no engine traffic at all")
        assertEquals(
            listOf(
                HeldStateHandoff(
                    route = LiteralInputRoute.SUNSHINE_STREAM,
                    releases = listOf(SunshineInputEvent.Key(0x41, false)),
                    generations = listOf(1L),
                    confirmed = false,
                    reason = "sunshine stream stopped; held input released by stream teardown (connection close)",
                ),
            ),
            fixture.handoffs,
            "the unreachable old route is flagged unconfirmed with the generation that pressed the key",
        )
    }

    /**
     * Scenario 2 — engine → Sunshine: a key pressed on the session connection
     * is released ON THE ENGINE before Sunshine takes over; the Sunshine
     * ledger only sees its own events.
     */
    @Test fun aKeyHeldOnTheEngineIsReleasedOnTheEngineWhenSunshineTakesOver() = runTest {
        val fixture = Fixture()

        fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Key(0x41, true)))

        fixture.phase.value = SunshineStreamPhase.STREAMING
        val dispatch = fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Key(0x41, false)))

        assertEquals(LiteralInputDispatch.Sent(LiteralInputRoute.SUNSHINE_STREAM), dispatch)
        assertEquals(1, fixture.engineKeyPresses(0x41), "the press landed on the engine")
        assertEquals(1, fixture.engineKeyReleases(0x41), "the ENGINE's ledger got the synthesized release")
        assertEquals(
            listOf<InputEvent>(InputEvent.Key(0x41, true), InputEvent.Key(0x41, false)),
            fixture.engine.sent,
            "the engine's ledger is balanced: its own press plus the synthesized release",
        )
        assertTrue(fixture.sunshine.flatten().isEmpty(), "the Sunshine ledger never sees an unpaired release")
        assertEquals(
            listOf(
                HeldStateHandoff(
                    route = LiteralInputRoute.SESSION_CONNECTION,
                    releases = listOf(SunshineInputEvent.Key(0x41, false)),
                    generations = listOf(1L),
                    confirmed = true,
                    reason = null,
                ),
            ),
            fixture.handoffs,
            "a reachable old route reports a confirmed handoff",
        )
    }

    /**
     * Scenario 3 — route loss mid-drag: the button went down on the engine,
     * the session connection died, and the next batch finds no route. The old
     * route's teardown owns the release (the host input owner raises held
     * input on disconnect — pinned by `disconnect_releases_held_keys_and_buttons`
     * on the Rust side), the handoff is flagged unconfirmed, and a later
     * batch on a revived route starts from a clean ledger.
     */
    @Test fun routeLossDuringAHeldDragReleasesViaTheOldRouteTeardownAndIsFlaggedUnconfirmed() = runTest {
        val fixture = Fixture()

        val down = fixture.dispatcher.dispatch(
            listOf(SunshineInputEvent.MoveAbsolute(0.5f, 0.5f), SunshineInputEvent.Button(0, true)),
        )
        assertEquals(LiteralInputDispatch.Sent(LiteralInputRoute.SESSION_CONNECTION), down)

        fixture.enginePresent = false
        val lost = fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Button(0, false)))

        assertEquals(LiteralInputDispatch.Failed(NO_LITERAL_INPUT_ROUTE_REASON), lost)
        assertEquals(1, fixture.engineButtonPresses(0), "the drag's press landed on the engine")
        assertEquals(0, fixture.engineButtonReleases(0), "no release is invented on a dead route")
        assertEquals(0, fixture.sunshineButtonReleases(0), "the Sunshine ledger is untouched")
        assertEquals(
            listOf(
                HeldStateHandoff(
                    route = LiteralInputRoute.SESSION_CONNECTION,
                    releases = listOf(SunshineInputEvent.Button(0, false)),
                    generations = listOf(1L),
                    confirmed = false,
                    reason = "session connection unavailable; held input left to the host input-owner teardown",
                ),
            ),
            fixture.handoffs,
            "the dead route's release is delegated to teardown and never claimed as confirmed",
        )

        // The route revives: a fresh pair starts from a clean per-route ledger.
        fixture.enginePresent = true
        val revived = fixture.dispatcher.dispatch(
            listOf(SunshineInputEvent.Key(0x42, true), SunshineInputEvent.Key(0x42, false)),
        )
        assertEquals(LiteralInputDispatch.Sent(LiteralInputRoute.SESSION_CONNECTION), revived)
        assertEquals(1, fixture.engineKeyPresses(0x42))
        assertEquals(1, fixture.engineKeyReleases(0x42))
    }

    /**
     * Scenario 4 — modifier held across the switch: the modifier's release is
     * synthesized on its press route only; input on the new route proceeds
     * unmodified, and the later physical modifier-up is swallowed.
     */
    @Test fun aModifierHeldAcrossARouteSwitchIsReleasedOnItsPressRouteOnly() = runTest {
        val fixture = Fixture()

        fixture.phase.value = SunshineStreamPhase.STREAMING
        fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Key(0xA0, true))) // VK_LSHIFT

        fixture.phase.value = SunshineStreamPhase.IDLE
        fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Key(0x11, true), SunshineInputEvent.Key(0x11, false)))
        fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Key(0xA0, false)))

        assertEquals(1, fixture.sunshineKeyPresses(0xA0))
        assertEquals(1, fixture.sunshineKeyReleases(0xA0), "the modifier was released on Sunshine, its press route")
        assertEquals(0, fixture.engineKeyReleases(0xA0), "the engine never sees the modifier at all")
        assertEquals(1, fixture.engineKeyPresses(0x11), "the new route still carries fresh input")
        assertEquals(1, fixture.engineKeyReleases(0x11))
    }

    /**
     * Scenario 5 — chord spanning the switch: both halves of a chord land on
     * ONE route (the press route); the other route sees neither half.
     */
    @Test fun aChordSpanningARouteSwitchStaysWholeOnItsPressRoute() = runTest {
        val fixture = Fixture()

        fixture.phase.value = SunshineStreamPhase.STREAMING
        fixture.dispatcher.dispatch(
            listOf(SunshineInputEvent.Key(0x41, true), SunshineInputEvent.Key(0x42, true)),
        )

        fixture.phase.value = SunshineStreamPhase.IDLE
        fixture.dispatcher.dispatch(
            listOf(SunshineInputEvent.Key(0x41, false), SunshineInputEvent.Key(0x42, false)),
        )

        assertEquals(
            listOf(
                listOf<SunshineInputEvent>(
                    SunshineInputEvent.Key(0x41, true),
                    SunshineInputEvent.Key(0x42, true),
                ),
                listOf(
                    SunshineInputEvent.Key(0x41, false),
                    SunshineInputEvent.Key(0x42, false),
                ),
            ),
            fixture.sunshine,
            "the whole chord — both presses and both synthesized releases — lands on Sunshine",
        )
        assertTrue(fixture.engine.sent.isEmpty(), "the engine ledger sees no part of the Sunshine chord")
        assertEquals(listOf(1L, 1L), fixture.handoffs.single().generations, "both chord members were pressed in generation 1")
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
        val fixture = Fixture(engineAlive = false)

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
        assertEquals(listOf<InputEvent>(InputEvent.MouseMove(640, 360, 1280, 720)), fixture.engine.sent)

        // Fractional accumulation survives the dispatcher's mapper.
        fixture.dispatcher.dispatch(listOf(SunshineInputEvent.MoveRelative(0.5f, 0f)), referenceSize = engineFrame)
        fixture.dispatcher.dispatch(listOf(SunshineInputEvent.MoveRelative(0.5f, 0f)), referenceSize = engineFrame)
        assertEquals(
            InputEvent.MouseMove(641, 360, 1280, 720),
            fixture.engine.sent.last(),
            "two +0.5 px moves accumulate to one whole pixel",
        )

        // A geometry change re-initializes the tracked cursor at the new center.
        fixture.dispatcher.dispatch(
            listOf(SunshineInputEvent.MoveRelative(0f, 0f)),
            referenceSize = LiteralInputReferenceSize(1920, 1080),
        )
        assertEquals(InputEvent.MouseMove(960, 540, 1920, 1080), fixture.engine.sent.last())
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
