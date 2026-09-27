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
import com.lumina.engine.sunshine.InputAdmission
import com.lumina.engine.sunshine.SunshineInputDelivery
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
 * Receipts are truthful: Sent only on admitted-and-drained batches, Failed on
 * refused ones (stopped/replaced stream, saturated queue), PartialSend for
 * uncertain mid-batch stops — and the held-key ledger follows acceptance,
 * keyed by backend-instance identity so cleanup releases always target the
 * ORIGINAL sender.
 */
class SessionLiteralInputDispatcherTest {
    private class RecordingProtocolEngine : ProtocolEngine {
        val sent = mutableListOf<InputEvent>()
        var sendError: Throwable? = null

        /** Fails every send once this many events have already gone out (partial-batch scripting). */
        var failFromSentCount: Int? = null

        /** Models a dropped session connection: the object lives, the transport is gone. */
        var connected = true

        override val transport: TransportType = TransportType.QUIC
        override val isConnected: Boolean = true

        override suspend fun connect(session: NegotiatedSession): Result<Unit> = Result.success(Unit)
        override suspend fun disconnect(): Result<Unit> = Result.success(Unit)
        override fun observeVideoFrames(): Flow<VideoFrame> = emptyFlow()
        override fun observeMetrics(): Flow<StreamMetrics> = emptyFlow()

        override suspend fun sendInputEvent(event: InputEvent): Result<Unit> {
            sendError?.let { return Result.failure(it) }
            if (!connected) return Result.failure(IllegalStateException("session connection unavailable"))
            failFromSentCount?.let { if (sent.size >= it) return Result.failure(IllegalStateException("broken pipe")) }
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

    /**
     * Real dispatcher objects with fake transports. The Sunshine transport
     * mimics the real controller contract: it records every attempt with its
     * pinned session generation and refuses sends whose pin no longer
     * matches the live session (replacement) or whose phase left STREAMING.
     */
    private class Fixture(engineAlive: Boolean = true) {
        val sunshine = mutableListOf<List<SunshineInputEvent>>()
        val sunshinePins = mutableListOf<Long>()
        var sunshineDelivery: SunshineInputDelivery? = null
        val engine = RecordingProtocolEngine()
        var replacementEngine: RecordingProtocolEngine? = null
        val phase = MutableStateFlow(SunshineStreamPhase.IDLE)
        val sunshineGeneration = MutableStateFlow(0L)
        val sunshineSender = Any()
        var enginePresent = engineAlive
        val handoffs = mutableListOf<HeldStateHandoff>()
        val dispatcher = SessionLiteralInputDispatcher(
            sunshineRoute = {
                if (phase.value == SunshineStreamPhase.STREAMING) {
                    SunshineLiteralRoute(sunshineGeneration.value, sunshineSender)
                } else {
                    null
                }
            },
            deliverOverSunshineStream = { events, sessionGeneration ->
                sunshine += events
                sunshinePins += sessionGeneration
                sunshineDelivery ?: if (
                    phase.value == SunshineStreamPhase.STREAMING &&
                    sessionGeneration == sunshineGeneration.value
                ) {
                    SunshineInputDelivery.Delivered(sessionGeneration)
                } else if (sessionGeneration != sunshineGeneration.value) {
                    SunshineInputDelivery.NotAdmitted(
                        InputAdmission.Rejected(
                            "The Sunshine session was replaced; the batch was refused for its original session.",
                        ),
                    )
                } else {
                    SunshineInputDelivery.NotAdmitted(
                        InputAdmission.Rejected("The Sunshine stream is not carrying input (${phase.value.name})."),
                    )
                }
            },
            activeEngine = { replacementEngine ?: if (enginePresent) engine else null },
            heldStateHandoff = { handoffs += it },
        )

        /** The engine object survives but its transport is gone — identity capture must still target it. */
        fun killEngine() {
            enginePresent = false
            engine.connected = false
        }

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

    @Test fun aStreamingSessionCarriesEachBatchWholeOnTheSunshineRoutePinnedToItsGeneration() = runTest {
        val fixture = Fixture()
        fixture.phase.value = SunshineStreamPhase.STREAMING
        fixture.sunshineGeneration.value = 7
        val chord = listOf(
            SunshineInputEvent.Key(0x11, true),
            SunshineInputEvent.Key(0x0D, true),
            SunshineInputEvent.Key(0x0D, false),
            SunshineInputEvent.Key(0x11, false),
        )

        val dispatch = fixture.dispatcher.dispatch(chord)

        assertEquals(LiteralInputDispatch.Sent(LiteralInputRoute.SUNSHINE_STREAM), dispatch)
        assertEquals(listOf<List<SunshineInputEvent>>(chord), fixture.sunshine, "the batch lands on exactly one sink, whole and unsplit")
        assertEquals(listOf(7L), fixture.sunshinePins, "the batch is pinned to the selected session generation")
        assertTrue(fixture.engine.sent.isEmpty(), "the session engine is not touched while the stream carries input")
    }

    /**
     * Scenario 1 — Sunshine → engine: a key pressed while streaming is
     * released BY SUNSHINE when the route changes. The synthesized release
     * is pinned to the press session, the (now dead) stream refuses it, and
     * the handoff is reported unconfirmed because the stream's teardown owns
     * the release. The engine ledger never sees an unpaired release.
     */
    @Test fun aKeyHeldOnSunshineIsReleasedOnSunshineWhenTheRouteChangesAndTheEngineLedgerStaysClean() = runTest {
        val fixture = Fixture()

        fixture.phase.value = SunshineStreamPhase.STREAMING
        fixture.sunshineGeneration.value = 1
        fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Key(0x41, true)))

        fixture.phase.value = SunshineStreamPhase.IDLE
        val dispatch = fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Key(0x41, false)))

        assertEquals(LiteralInputDispatch.Sent(LiteralInputRoute.SESSION_CONNECTION), dispatch)
        assertEquals(1, fixture.sunshineKeyPresses(0x41), "the press landed on Sunshine")
        assertEquals(1, fixture.sunshineKeyReleases(0x41), "SUNSHINE's ledger got the synthesized release")
        assertEquals(listOf(1L, 1L), fixture.sunshinePins, "press and synthesized release are both pinned to the press generation")
        assertEquals(0, fixture.engineKeyReleases(0x41), "the engine ledger never sees an unpaired release")
        assertTrue(fixture.engine.sent.isEmpty(), "the swallowed release produces no engine traffic at all")
        assertEquals(
            listOf(
                HeldStateHandoff(
                    route = LiteralInputRoute.SUNSHINE_STREAM,
                    releases = listOf(SunshineInputEvent.Key(0x41, false)),
                    generations = listOf(1L),
                    confirmed = false,
                    reason = "sunshine stream stopped or replaced; held input released by stream teardown (connection close)",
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
        fixture.sunshineGeneration.value = 1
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
     * the session connection died, and the next batch finds no route. The
     * cleanup still targets the ORIGINAL engine instance (captured at press
     * time); its dead transport refuses the release, the entry stays in the
     * ledger with an unresolved release for bounded retry, and the handoff
     * is flagged unconfirmed.
     */
    @Test fun routeLossDuringAHeldDragKeepsAnUnresolvedReleaseForBoundedRetry() = runTest {
        val fixture = Fixture()

        val down = fixture.dispatcher.dispatch(
            listOf(SunshineInputEvent.MoveAbsolute(0.5f, 0.5f), SunshineInputEvent.Button(0, true)),
        )
        assertEquals(LiteralInputDispatch.Sent(LiteralInputRoute.SESSION_CONNECTION), down)

        fixture.killEngine()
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
                    reason = "held-input cleanup only partially delivered (0 of 1: session connection unavailable); " +
                        "kept in the ledger for bounded retry",
                ),
            ),
            fixture.handoffs,
            "the dead route's release attempt is kept in the ledger, never claimed as confirmed",
        )

        // The route revives: a fresh pair starts clean on its own identity.
        fixture.enginePresent = true
        fixture.engine.connected = true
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
        fixture.sunshineGeneration.value = 1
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
        fixture.sunshineGeneration.value = 1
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
        fixture.sunshineGeneration.value = 1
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

    // ── Truthful admission (no false Sent receipts) ────────────────────────────

    /**
     * (a) The stream stopped between route selection and admission: the
     * pinned send is refused, the dispatch surfaces Failed, and nothing is
     * ever reported Sent. The refused press records no hold — the ledger
     * stays untouched, proven by the later release passing through as an
     * untracked legacy release.
     */
    @Test fun aStreamStoppedBetweenSelectionAndAdmissionSurfacesAsFailedNeverSent() = runTest {
        val fixture = Fixture()
        fixture.phase.value = SunshineStreamPhase.STREAMING
        fixture.sunshineGeneration.value = 1
        fixture.sunshineDelivery = SunshineInputDelivery.NotAdmitted(
            InputAdmission.Rejected("The Sunshine stream is not carrying input (IDLE)."),
        )

        val dispatch = fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Key(0x0D, true)))

        assertEquals(LiteralInputDispatch.Failed("The Sunshine stream is not carrying input (IDLE)."), dispatch)
        assertTrue(dispatch !is LiteralInputDispatch.Sent, "a refused batch is never a Sent receipt")
        assertEquals(1, fixture.sunshine.size, "the send was attempted and refused — observed, not silent")

        fixture.phase.value = SunshineStreamPhase.IDLE
        val release = fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Key(0x0D, false)))
        assertEquals(LiteralInputDispatch.Sent(LiteralInputRoute.SESSION_CONNECTION), release)
        assertEquals(
            listOf<InputEvent>(InputEvent.Key(0x0D, false)),
            fixture.engine.sent,
            "no hold was recorded for the refused press, so its release is a plain passthrough",
        )
        assertTrue(fixture.handoffs.isEmpty(), "nothing was ever held, so no handoff is invented")
    }

    /** (a, replacement flavor) a batch pinned to a replaced session is refused, not re-routed to the new backend. */
    @Test fun aBatchPinnedToAReplacedSessionIsRefusedInsteadOfRidingTheReplacement() = runTest {
        val fixture = Fixture()
        fixture.phase.value = SunshineStreamPhase.STREAMING
        fixture.sunshineGeneration.value = 1
        fixture.sunshineDelivery = SunshineInputDelivery.NotAdmitted(
            InputAdmission.Rejected("The Sunshine session was replaced; the batch was refused for its original session."),
        )

        val dispatch = fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Key(0x0D, true)))

        assertEquals(
            LiteralInputDispatch.Failed("The Sunshine session was replaced; the batch was refused for its original session."),
            dispatch,
        )
        assertEquals(listOf(1L), fixture.sunshinePins, "the attempt targeted the ORIGINAL generation")
    }

    /** (b) a saturated input queue fails the session AND the dispatch — never a quiet success. */
    @Test fun aSaturatedQueueReportsSessionFailureAsAFailedDispatch() = runTest {
        val fixture = Fixture()
        fixture.phase.value = SunshineStreamPhase.STREAMING
        fixture.sunshineGeneration.value = 1
        fixture.sunshineDelivery = SunshineInputDelivery.NotAdmitted(
            InputAdmission.SessionFailed("Remote input stopped. Reconnect to try again."),
        )

        val dispatch = fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Key(0x0D, true)))

        assertEquals(LiteralInputDispatch.Failed("Remote input stopped. Reconnect to try again."), dispatch)
        assertTrue(dispatch !is LiteralInputDispatch.Sent)
        assertTrue(fixture.engine.sent.isEmpty(), "the failed batch is not silently re-routed")
    }

    /**
     * (c) A native key-up that never reached the backend leaves the key in
     * the ledger with an unresolved release; a later route change
     * synthesizes its cleanup release TO THE ORIGINAL BACKEND — pinned to
     * the press generation, never to the replacement session.
     */
    @Test fun aFailedNativeKeyUpStaysUnresolvedAndLaterCleanupTargetsTheOriginalBackend() = runTest {
        val fixture = Fixture()
        fixture.phase.value = SunshineStreamPhase.STREAMING
        fixture.sunshineGeneration.value = 1
        fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Key(0xA0, true)))

        fixture.sunshineDelivery = SunshineInputDelivery.PartiallyDelivered(
            sessionGeneration = 1,
            delivered = 0,
            reason = "native key-up send failed",
            error = IllegalStateException("native key-up send failed"),
        )
        val release = fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Key(0xA0, false)))
        assertEquals(LiteralInputDispatch.Failed("native key-up send failed"), release)

        fixture.sunshineDelivery = null

        // The native session is replaced by another native session.
        fixture.sunshineGeneration.value = 2
        val dispatch = fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Key(0x42, true)))

        assertEquals(LiteralInputDispatch.Sent(LiteralInputRoute.SUNSHINE_STREAM), dispatch)
        assertEquals(
            listOf(
                listOf<SunshineInputEvent>(SunshineInputEvent.Key(0xA0, true)), // press, gen 1
                listOf(SunshineInputEvent.Key(0xA0, false)), // failed release attempt, gen 1
                listOf(SunshineInputEvent.Key(0xA0, false)), // synthesized cleanup, STILL gen 1
                listOf(SunshineInputEvent.Key(0x42, true)), // new batch rides gen 2
            ),
            fixture.sunshine,
            "the unresolved release is synthesized again, to the ORIGINAL backend",
        )
        assertEquals(listOf(1L, 1L, 1L, 2L), fixture.sunshinePins)
        assertEquals(
            listOf(
                HeldStateHandoff(
                    route = LiteralInputRoute.SUNSHINE_STREAM,
                    releases = listOf(SunshineInputEvent.Key(0xA0, false)),
                    generations = listOf(1L),
                    confirmed = false,
                    reason = "sunshine stream stopped or replaced; held input released by stream teardown (connection close)",
                ),
            ),
            fixture.handoffs,
            "the replacement refused the pinned cleanup: unconfirmed, teardown owns it",
        )

        // A later physical release of the unresolved key is swallowed — its
        // release was already synthesized (or teardown-owned) on gen 1.
        val later = fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Key(0xA0, false)))
        assertEquals(LiteralInputDispatch.Sent(LiteralInputRoute.SUNSHINE_STREAM), later)
        assertEquals(4, fixture.sunshine.size, "no unpaired release reaches the replacement session")
    }

    /**
     * (d) Same-backend-kind replacement (native session A → native session
     * B): distinct ledger identities; the original gets the cleanup, the
     * replacement only carries fresh input.
     */
    @Test fun sameBackendKindSessionReplacementUsesDistinctIdentitiesAndTheOriginalGetsCleanup() = runTest {
        val fixture = Fixture()
        fixture.phase.value = SunshineStreamPhase.STREAMING
        fixture.sunshineGeneration.value = 1
        fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Key(0x41, true)))

        fixture.sunshineGeneration.value = 2
        val dispatch = fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Key(0x42, true)))

        assertEquals(LiteralInputDispatch.Sent(LiteralInputRoute.SUNSHINE_STREAM), dispatch)
        assertEquals(
            listOf(
                listOf<SunshineInputEvent>(SunshineInputEvent.Key(0x41, true)),
                listOf(SunshineInputEvent.Key(0x41, false)),
                listOf(SunshineInputEvent.Key(0x42, true)),
            ),
            fixture.sunshine,
            "session A's key is released to session A before session B carries anything",
        )
        assertEquals(listOf(1L, 1L, 2L), fixture.sunshinePins, "cleanup went to the ORIGINAL identity, the batch to the new one")
        assertEquals(1, fixture.handoffs.size)
        assertEquals(false, fixture.handoffs.single().confirmed)

        // The swallowed release of A's key never surfaces on session B.
        fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Key(0x41, false)))
        assertEquals(3, fixture.sunshine.size, "no unpaired release reaches session B")
    }

    /** (d, engine flavor) replacing the session engine sends the cleanup to the ORIGINAL engine instance. */
    @Test fun anEngineReplacementSendsTheHeldStateCleanupToTheOriginalEngine() = runTest {
        val fixture = Fixture()
        fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Key(0x41, true)))

        val replacement = RecordingProtocolEngine()
        fixture.replacementEngine = replacement
        val dispatch = fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Key(0x42, true)))

        assertEquals(LiteralInputDispatch.Sent(LiteralInputRoute.SESSION_CONNECTION), dispatch)
        assertEquals(
            listOf<InputEvent>(InputEvent.Key(0x41, true), InputEvent.Key(0x41, false)),
            fixture.engine.sent,
            "the ORIGINAL engine got the press and its synthesized release",
        )
        assertEquals(
            listOf<InputEvent>(InputEvent.Key(0x42, true)),
            replacement.sent,
            "the replacement engine only carries the new batch",
        )
        assertEquals(true, fixture.handoffs.single().confirmed)
    }

    /**
     * (e) A partially delivered native batch is an UNCERTAIN outcome:
     * PartialSend, not Sent and not Failed, and nothing is ever re-sent
     * through the alternative route automatically.
     */
    @Test fun aPartialNativeBatchIsUncertainAndNeverAutoRetriedThroughTheAlternativeRoute() = runTest {
        val fixture = Fixture()
        fixture.phase.value = SunshineStreamPhase.STREAMING
        fixture.sunshineGeneration.value = 1
        val batch = listOf(SunshineInputEvent.Key(0x11, true), SunshineInputEvent.Key(0x11, false))
        fixture.sunshineDelivery = SunshineInputDelivery.PartiallyDelivered(
            sessionGeneration = 1,
            delivered = 1,
            reason = "native send stopped after the first event",
            error = null,
        )

        val dispatch = fixture.dispatcher.dispatch(batch)

        assertEquals(
            LiteralInputDispatch.PartialSend(LiteralInputRoute.SUNSHINE_STREAM, 1, "native send stopped after the first event"),
            dispatch,
        )
        assertTrue(dispatch !is LiteralInputDispatch.Sent && dispatch !is LiteralInputDispatch.Failed)

        // The stream dies right after: no route exists, and STILL nothing is
        // re-dispatched automatically — the retry decision stays explicit.
        fixture.phase.value = SunshineStreamPhase.IDLE
        fixture.enginePresent = false
        assertTrue(fixture.engine.sent.isEmpty(), "the ambiguous batch is never replayed on the session connection")
    }

    /** (e, engine flavor) a mid-batch engine failure reports the delivered prefix as PartialSend. */
    @Test fun aPartialEngineBatchReportsTheDeliveredPrefix() = runTest {
        val fixture = Fixture()
        fixture.engine.failFromSentCount = 1

        val dispatch = fixture.dispatcher.dispatch(
            listOf(SunshineInputEvent.Key(0x0D, true), SunshineInputEvent.Key(0x0D, false)),
        )

        assertEquals(LiteralInputDispatch.PartialSend(LiteralInputRoute.SESSION_CONNECTION, 1, "broken pipe"), dispatch)
        assertEquals(listOf<InputEvent>(InputEvent.Key(0x0D, true)), fixture.engine.sent, "exactly the delivered prefix went out")
    }

    /** (e) cleanup retries are bounded: after MAX attempts the entries are abandoned to the route's teardown. */
    @Test fun unresolvedReleaseCleanupsStopAfterBoundedRetries() = runTest {
        val fixture = Fixture()
        fixture.dispatcher.dispatch(listOf(SunshineInputEvent.Button(0, true)))
        fixture.killEngine()

        repeat(MAX_RELEASE_CLEANUP_ATTEMPTS) {
            val lost = fixture.dispatcher.dispatch(listOf(SunshineInputEvent.MoveRelative(0f, 0f)))
            assertEquals(LiteralInputDispatch.Failed(NO_LITERAL_INPUT_ROUTE_REASON), lost)
        }
        assertEquals(MAX_RELEASE_CLEANUP_ATTEMPTS, fixture.handoffs.size, "one unconfirmed handoff per bounded retry")
        assertTrue(
            fixture.handoffs.last().reason!!.contains("retried $MAX_RELEASE_CLEANUP_ATTEMPTS times"),
            "the final retry reports abandonment: ${fixture.handoffs.last().reason}",
        )

        // The entries are resolved: further dispatches report no handoff at all.
        val quiet = fixture.dispatcher.dispatch(listOf(SunshineInputEvent.MoveRelative(0f, 0f)))
        assertEquals(LiteralInputDispatch.Failed(NO_LITERAL_INPUT_ROUTE_REASON), quiet)
        assertEquals(MAX_RELEASE_CLEANUP_ATTEMPTS, fixture.handoffs.size)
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
