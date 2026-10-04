package com.lumina.engine.protocol

import com.lumina.domain.model.Capability
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.Resolution
import com.lumina.domain.model.SessionRole
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.VideoCodec
import com.lumina.engine.decode.DesktopNativeFrames
import com.lumina.engine.rust.NativeLibraryLoader
import com.lumina.engine.rust.RustEngineBridge
import com.sun.jna.Memory
import com.sun.jna.Pointer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Explicit opt-in: run scripts/fixtures/native-visual-input.py on the test host first. */
class NativeVisualInputAcceptanceTest {
    @Test
    fun inputsReachLinuxAndAppearInDecodedVideoDuringSustainedSession() = runBlocking {
        val address = System.getenv("LUMINA_ACCEPTANCE_HOST")
        val directory = System.getenv("LUMINA_ACCEPTANCE_IDENTITY_DIR")
        assumeTrue(
            "Requires the disposable visual input fixture",
            System.getenv("LUMINA_ACCEPTANCE_VISUAL_INPUT") == "1" && address != null && directory != null,
        )
        val identity = Path.of(requireNotNull(directory))
        NativeLibraryLoader.ensureLoaded()
        val bridge = RustEngineBridge()
        val engine = LuminaProtocolEngine(bridge)
        val caps = Capability(videoCodec = VideoCodec.H264, maxFps = 60, maxResolution = Resolution.HD_1080P)
        val iterations = System.getenv("LUMINA_ACCEPTANCE_ITERATIONS")?.toInt() ?: 45
        require(iterations in 1..100)
        val samples = mutableMapOf<String, MutableList<Long>>()
        val frameClockOffsets = mutableMapOf<String, MutableList<Long>>()
        var baselineFrameOffset: Long? = null
        val companionJson = Json { ignoreUnknownKeys = true }
        val timelineEnabled = System.getenv("LUMINA_ACCEPTANCE_INPUT_TIMELINE") == "1"
        val frames = AtomicInteger()
        val latestMetrics = AtomicReference(StreamMetrics())
        val metricsObserver = launch(start = CoroutineStart.UNDISPATCHED) {
            engine.observeMetrics().collect { latestMetrics.set(it) }
        }
        val markerReader = MarkerReader()
        val frameObserver = launch(start = CoroutineStart.UNDISPATCHED) {
            engine.observeVideoFrames().collect {
                frames.incrementAndGet()
                markerReader.latest = it
            }
        }
        try {
            repeat(2) { connection ->
                if (timelineEnabled) println("native_input_clock ${Json.encodeToString(clockAnchor(connection, "before_connect"))}")
                val initial = async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(15_000) { engine.observeVideoFrames().first { markerReader.read(it) != null } }
                }
                engine.connect(
                    NegotiatedSession(
                        sessionId = "visual-input-${UUID.randomUUID()}",
                        role = SessionRole.VIEWER,
                        hostCapabilities = caps,
                        clientCapabilities = caps,
                        agreed = caps,
                        hostAddress = requireNotNull(address),
                        certPath = identity.resolve("cert.der").toString(),
                        e2eeCredential = Files.readString(identity.resolve("credential")).trim(),
                    ),
                ).getOrThrow()
                initial.await()
                if (connection == 0 && System.getenv("LUMINA_ACCEPTANCE_VIDEO_PAUSE") == "1") {
                    engine.setDesktopVideoEnabled(false).getOrThrow()
                    delay(1000) // Allow the already sent frames to drain.
                    val pausedFrames = frames.get()
                    val previousTimestamp = requireNotNull(markerReader.latest).timestampUs
                    delay(6000) // Longer than the transport's stalled-viewer deadline.
                    assertTrue(frames.get() == pausedFrames, "Paused video must stop producing frames")
                    val resumed = async(start = CoroutineStart.UNDISPATCHED) {
                        withTimeout(5000) {
                            engine.observeVideoFrames().first {
                                it.timestampUs > previousTimestamp && markerReader.read(it) != null
                            }
                        }
                    }
                    val started = System.nanoTime()
                    engine.setDesktopVideoEnabled(true).getOrThrow()
                    resumed.await()
                    println("native_video pause_ms=7000 fresh_resume_ms=${(System.nanoTime() - started) / 1_000_000}")
                }
                if (connection == 0 && System.getenv("LUMINA_ACCEPTANCE_PENDING_RENEWAL") == "1") {
                    verifyPendingRenewal(bridge, engine, markerReader)
                }
                if (System.getenv("LUMINA_ACCEPTANCE_SNAPSHOT_PROFILE") == "1") {
                    profileSnapshots(bridge)
                }
                if (System.getenv("LUMINA_ACCEPTANCE_COMMAND_PROFILE") == "1") {
                    if (connection == 0) profileMenuLaunch(engine)
                    profileCommands(engine, markerReader)
                    profileWireCommand(bridge, engine, markerReader)
                }
                val stressIcons = System.getenv("LUMINA_ACCEPTANCE_VISIBLE_ICON_STRESS") == "1"
                repeat(iterations) { iteration ->
                    // Never deliver test keys to a personal app if focus was changed.
                    val snapshotStarted = System.nanoTime()
                    val snapshot = engine.fetchDesktopCompanion().getOrThrow()
                    val snapshotFinished = System.nanoTime()
                    samples.getOrPut("snapshot") { mutableListOf() }.add((snapshotFinished - snapshotStarted) / 1_000_000)
                    assertTrue(
                        !snapshot.locked &&
                            snapshot.windows.any {
                                it.focused && it.app == "com.lumina.visual.acceptance"
                            },
                        "Disposable fixture must own focus",
                    )
                    val kind = when (iteration % 3) {
                        0 -> "click"
                        1 -> "key"
                        else -> "scroll"
                    }
                    // The first replayed keyframe may precede the host's fresh
                    // reconnect keyframe. Use the latest pixels after the
                    // authoritative focus check, rather than an old counter.
                    val current = requireNotNull(markerReader.latest?.let(markerReader::read))
                    val keyboardCase = (iteration / 3) % 5
                    val modifier = if (kind == "key" && keyboardCase == 4) 0x11 else null
                    val expected = (current + if (modifier != null) 2 else 1) % 256
                    val acknowledgement = async(start = CoroutineStart.UNDISPATCHED) {
                        awaitDecodedAcknowledgement(engine.observeVideoFrames(), expected, timelineEnabled, markerReader::readPixels)
                    }
                    val pointerX = if (System.getenv("LUMINA_ACCEPTANCE_FIXED_POINTER") == "1") 962 else 960 + (iteration % 3)
                    val mouseMoveStarted = if (timelineEnabled) System.nanoTime() else null
                    var mouseMoveFinished: Long? = null
                    var mouseMoveSucceeded = false
                    try {
                        engine.sendInputEvent(InputEvent.MouseMove(pointerX, 701, 1920, 1080)).getOrThrow()
                        mouseMoveSucceeded = true
                    } finally {
                        if (timelineEnabled) {
                            mouseMoveFinished = System.nanoTime()
                            println(
                                "native_input_stage " + Json.encodeToString(
                                    InputStage(
                                        connection,
                                        iteration,
                                        kind,
                                        SendTimeline(
                                            "mouse_move",
                                            requireNotNull(mouseMoveStarted),
                                            requireNotNull(mouseMoveFinished),
                                            mouseMoveSucceeded,
                                        ),
                                    ),
                                ),
                            )
                        }
                    }
                    val icons = if (connection == 1 && stressIcons) {
                        val references = snapshot.menu.mapNotNull { it.icon }.distinctBy { it.hash }
                        assertTrue(references.isNotEmpty(), "The real host catalog must contain icons")
                        assertTrue(references.all { it.dataBase64.isEmpty() }, "Menu snapshots must carry icon references")
                        val hashes = references.mapNotNull { it.hash }
                        val visibleHashes = (hashes.drop((iteration * 8) % hashes.size) + hashes).take(8).distinct()
                        async(Dispatchers.IO) {
                            val started = System.nanoTime()
                            val assets = engine.loadCompanionIcons(visibleHashes).getOrThrow()
                            assertTrue(
                                assets.mapNotNull { it.hash }.toSet() == visibleHashes.toSet(),
                                "Visible icon pixels must be delivered",
                            )
                            assertTrue(assets.all { it.dataBase64.isNotEmpty() && it.mimeType == "image/png" })
                            val finished = System.nanoTime()
                            println(
                                "native_icons count=${assets.size} base64_bytes=${assets.sumOf { it.dataBase64.length }} " +
                                    "roundtrip_ms=${(finished - started) / 1_000_000}",
                            )
                            if (timelineEnabled) LoadTimeline(started, finished) else null
                        }
                    } else {
                        null
                    }
                    val bulk = if (connection == 1 && System.getenv("LUMINA_ACCEPTANCE_FULL_SNAPSHOT_STRESS") == "1") {
                        async(Dispatchers.IO) {
                            val started = System.nanoTime()
                            val wire = bridge.desktopCompanionRequest(Json.encodeToString(DesktopCompanionAction("snapshot")))
                            val response = companionJson.decodeFromString<CompanionWireResponse>(wire)
                            assertTrue(!response.requireSupportedSnapshot().catalogUnchanged)
                            val finished = System.nanoTime()
                            println(
                                "native_bulk decoded_json_bytes=${wire.toByteArray().size} roundtrip_ms=${(finished - started) / 1_000_000}",
                            )
                            if (timelineEnabled) LoadTimeline(started, finished) else null
                        }.also { delay(20) }
                    } else {
                        null
                    }
                    val sendSteps = if (timelineEnabled) mutableListOf<SendTimeline>() else null
                    suspend fun sendMeasured(event: InputEvent, step: String) {
                        val before = if (timelineEnabled) System.nanoTime() else null
                        var succeeded = false
                        try {
                            engine.sendInputEvent(event).getOrThrow()
                            succeeded = true
                        } finally {
                            if (before != null) sendSteps?.add(SendTimeline(step, before, System.nanoTime(), succeeded))
                        }
                    }
                    var sendFinished: Long? = null
                    var acknowledgedFrame: DecodedAcknowledgement? = null
                    var catalogLoad: LoadTimeline? = null
                    var iconLoad: LoadTimeline? = null
                    var failureType: String? = null
                    val started = System.nanoTime()
                    try {
                        when (kind) {
                            "click" -> {
                                val button = (iteration / 3) % 3
                                sendMeasured(InputEvent.MouseButton(button, true), "button_down")
                                sendMeasured(InputEvent.MouseButton(button, false), "button_up")
                            }
                            "key" -> {
                                val code = when (keyboardCase) {
                                    0 -> 0x87 // F24
                                    1, 4 -> 0x41 // A, Ctrl+A
                                    2 -> 0x09 // Tab
                                    else -> 0x1B // Escape
                                }
                                if (modifier != null) sendMeasured(InputEvent.Key(modifier, true), "modifier_down")
                                sendMeasured(InputEvent.Key(code, true), "key_down")
                                sendMeasured(InputEvent.Key(code, false), "key_up")
                                if (modifier != null) sendMeasured(InputEvent.Key(modifier, false), "modifier_up")
                            }
                            else -> {
                                val scroll = if ((iteration / 3) % 2 == 0) InputEvent.MouseScroll(0, 1) else InputEvent.MouseScroll(1, 0)
                                sendMeasured(scroll, "scroll")
                            }
                        }
                        sendFinished = if (timelineEnabled) System.nanoTime() else null
                        val response = acknowledgement.await().also { acknowledgedFrame = it }
                        val acknowledged = response.observedNs
                        val frameClockOffset = (acknowledged / 1000 - response.sourceTimestampUs) / 1000
                        val elapsed = measuredInputMillis(response, started)
                        val sampleKind = if (bulk != null) "${kind}_bulk" else kind
                        frameClockOffsets.getOrPut(sampleKind) { mutableListOf() }.add(frameClockOffset)
                        if (System.getenv("LUMINA_ACCEPTANCE_FULL_SNAPSHOT_STRESS") == "1") {
                            println("native_input kind=$kind bulk=${bulk != null} decoded_ack_ms=$elapsed")
                            val metrics = latestMetrics.get()
                            println(
                                "native_input_metrics queue=${metrics.queueDepth}/${metrics.queueCapacity} decoded_fps=${metrics.decodedFps}",
                            )
                        }
                        samples.getOrPut(sampleKind) { mutableListOf() }.add(elapsed)
                        catalogLoad = bulk?.await()
                        iconLoad = icons?.await()
                        assertTrue(engine.isConnected)
                    } catch (error: Throwable) {
                        failureType = error.javaClass.simpleName
                        throw error
                    } finally {
                        if (timelineEnabled) {
                            println(
                                "native_input_timeline " + Json.encodeToString(
                                    InputTimeline(
                                        connection, iteration, kind, bulk != null, icons != null, current, expected,
                                        snapshotStarted, snapshotFinished, mouseMoveStarted, mouseMoveFinished,
                                        started, sendFinished, sendSteps.orEmpty(), acknowledgedFrame,
                                        catalogLoad, iconLoad, failureType,
                                    ),
                                ),
                            )
                        }
                    }
                    delay(1500)
                }
                if (System.getenv("LUMINA_ACCEPTANCE_ANIMATED_VIDEO") == "1") {
                    assertTrue(latestMetrics.get().decodedFps > 0, "Moving native video must publish measured decode metrics")
                }
                engine.disconnect().getOrThrow()
                if (timelineEnabled) println("native_input_clock ${Json.encodeToString(clockAnchor(connection, "after_disconnect"))}")
                println("native_visual connection=$connection acknowledged=$iterations")
                if (connection == 0) {
                    val baseline = frameClockOffsets.values.flatten().sorted()
                    baselineFrameOffset = baseline[baseline.size / 2]
                }
                if (System.getenv("LUMINA_ACCEPTANCE_FULL_SNAPSHOT_STRESS") == "1") {
                    frameClockOffsets.forEach { (kind, offsets) ->
                        val relative = offsets.map { it - requireNotNull(baselineFrameOffset) }.sorted()
                        println(
                            "native_frame_age kind=$kind relative_p50_ms=${relative[relative.size / 2]} " +
                                "relative_p95_ms=${relative[(relative.size * 95 / 100).coerceAtMost(relative.lastIndex)]} " +
                                "claim=change_from_unstressed_clock_offset_baseline_including_pixel_read",
                        )
                    }
                }
                report(samples, enforceBudget = connection == 1)
                delay(1000)
            }
            println("native_visual decoded_frames=${frames.get()}")
            if (System.getenv("LUMINA_ACCEPTANCE_ANIMATED_VIDEO") == "1") {
                assertTrue(frames.get() >= iterations * 20, "Moving fixture must continue delivering video across both sessions")
            }
        } finally {
            metricsObserver.cancel()
            frameObserver.cancel()
            markerReader.close()
            engine.disconnect().getOrThrow()
        }
    }

    private suspend fun awaitDecodedAcknowledgement(
        frames: Flow<VideoFrame>,
        expectedCounter: Int,
        timelineEnabled: Boolean,
        readPixels: (VideoFrame) -> PixelRead?,
        monotonic: () -> Long = System::nanoTime,
    ): DecodedAcknowledgement {
        var matchedReadStarted: Long? = null
        var matchedReadFinished: Long? = null
        var matchedPixels: PixelRead? = null
        val frame = withTimeout(3000) {
            frames.first {
                val started = if (timelineEnabled) monotonic() else null
                val pixels = readPixels(it)
                val finished = if (timelineEnabled) monotonic() else null
                if (pixels?.counter == expectedCounter) {
                    matchedPixels = pixels
                    matchedReadStarted = started
                    matchedReadFinished = finished
                    true
                } else {
                    false
                }
            }
        }
        return DecodedAcknowledgement(
            monotonic(),
            requireNotNull(matchedPixels).actualPixelSourceTimestampUs,
            expectedCounter,
            matchedReadStarted,
            matchedReadFinished,
            if (matchedReadStarted != null && matchedReadFinished != null) {
                requireNotNull(matchedReadFinished) - requireNotNull(matchedReadStarted)
            } else {
                null
            },
            noticeTimestampUs = frame.timestampUs,
        )
    }

    private fun measuredInputMillis(acknowledgement: DecodedAcknowledgement, batchStartedNs: Long): Long {
        assertTrue(
            acknowledgement.observedNs >= batchStartedNs,
            "Decoded acknowledgement preceded measured input; fixture sequence is invalid",
        )
        return (acknowledgement.observedNs - batchStartedNs) / 1_000_000
    }

    /** Local anchors bracket the wall read; they do not synchronize the two computers. */
    private fun clockAnchor(
        connection: Int,
        phase: String,
        monotonic: () -> Long = System::nanoTime,
        wall: () -> Instant = Instant::now,
    ): ClockAnchor {
        val before = monotonic()
        val instant = wall()
        val after = monotonic()
        return ClockAnchor(connection, phase, before, instant.epochSecond * 1_000_000_000 + instant.nano, after)
    }

    @Serializable
    private data class ClockAnchor(
        val connection: Int,
        val phase: String,
        val viewerMonotonicBeforeNs: Long,
        val viewerWallUnixNs: Long,
        val viewerMonotonicAfterNs: Long,
    )

    @Serializable
    private data class DecodedAcknowledgement(
        val observedNs: Long,
        // Source PTS belongs to the copied decoded pixels, which may be newer
        // than the notice consumed by the observer when native frames coalesce.
        val sourceTimestampUs: Long,
        val counter: Int,
        // The predicate enters immediately before this exact frame's native pixel read.
        val observerEnteredNs: Long?,
        val pixelReadFinishedNs: Long?,
        val pixelReadDurationNs: Long?,
        val noticeTimestampUs: Long = sourceTimestampUs,
    )

    private data class PixelRead(val counter: Int, val actualPixelSourceTimestampUs: Long)

    @Serializable
    private data class LoadTimeline(val startedNs: Long, val finishedNs: Long)

    @Serializable
    private data class SendTimeline(val step: String, val startedNs: Long, val finishedNs: Long, val succeeded: Boolean)

    @Serializable
    private data class InputStage(val connection: Int, val index: Int, val kind: String, val stage: SendTimeline)

    @Serializable
    private data class InputTimeline(
        val connection: Int,
        val index: Int,
        val kind: String,
        val catalogStress: Boolean,
        val iconStress: Boolean,
        val beforeCounter: Int,
        val expectedCounter: Int,
        val snapshotStartedNs: Long,
        val snapshotFinishedNs: Long,
        val mouseMoveStartedNs: Long?,
        val mouseMoveFinishedNs: Long?,
        val sendBatchStartedNs: Long,
        val sendBatchFinishedNs: Long?,
        val sendSteps: List<SendTimeline>,
        val acknowledgement: DecodedAcknowledgement?,
        val catalogLoad: LoadTimeline?,
        val iconLoad: LoadTimeline?,
        val failureType: String?,
    )

    @Test
    fun timelineRetainsAcknowledgedSourceClockAndFailedSend() {
        // Host source time deliberately differs from the viewer monotonic clock.
        val ack = DecodedAcknowledgement(300, 1_791_093_520_000_000, 0, 200, 250, 50)
        val record = InputTimeline(
            1, 44, "key", true, true, 254, 0, 10, 20, 30, 40, 100, null,
            listOf(SendTimeline("modifier_down", 100, 120, true), SendTimeline("key_down", 130, 140, false)),
            ack, LoadTimeline(50, 400), null, "IOException",
        )
        val roundtrip = Json.decodeFromString<InputTimeline>(Json.encodeToString(record))
        assertEquals(record, roundtrip)
        assertEquals(ack.sourceTimestampUs, roundtrip.acknowledgement?.sourceTimestampUs)
        assertEquals(0, roundtrip.expectedCounter) // Ctrl counter wraps; no sample is discarded.
        assertEquals(false, roundtrip.sendSteps.last().succeeded)
        assertEquals(50L, roundtrip.acknowledgement?.pixelReadDurationNs)
    }

    @Test
    fun timelineClockAnchorBracketsWallReadWithoutMixingClockDomains() {
        var calls = 0
        val anchor = clockAnchor(
            0,
            "before_connect",
            monotonic = { if (calls++ == 0) 7 else 11 },
            wall = { Instant.ofEpochSecond(1_791_093_520, 123) },
        )
        assertEquals(7L, anchor.viewerMonotonicBeforeNs)
        assertEquals(11L, anchor.viewerMonotonicAfterNs)
        assertEquals(1_791_093_520_000_000_123L, anchor.viewerWallUnixNs)
        assertEquals(anchor, Json.decodeFromString<ClockAnchor>(Json.encodeToString(anchor)))
    }

    @Test
    fun timelinePixelReadBelongsToExactFirstAcknowledgedFrame() = runBlocking {
        fun frame(timestamp: Long) = VideoFrame(1920, 1080, timestamp, byteArrayOf(), 7680)
        val sourceTimestamp = 1_791_093_520_000_000L
        val clock = listOf(10L, 30L, 50L, 80L, 90L).iterator()
        val inspected = mutableListOf<Long>()
        val ack = awaitDecodedAcknowledgement(
            flowOf(frame(1000), frame(sourceTimestamp), frame(sourceTimestamp + 1)),
            0,
            true,
            readPixels = {
                inspected.add(it.timestampUs)
                if (it.timestampUs == 1000L) null else PixelRead(0, it.timestampUs)
            },
            monotonic = { clock.next() },
        )
        assertEquals(listOf(1000L, sourceTimestamp), inspected)
        assertEquals(DecodedAcknowledgement(90, sourceTimestamp, 0, 50, 80, 30), ack)
    }

    @Test
    fun timelineDisabledAddsNoPixelClockSampling() = runBlocking {
        var clockReads = 0
        val frame = VideoFrame(1920, 1080, 1_791_093_520_000_000, byteArrayOf(), 7680)
        val ack = awaitDecodedAcknowledgement(
            flowOf(frame),
            1,
            false,
            readPixels = { PixelRead(1, it.timestampUs) },
            monotonic = {
                clockReads++
                100
            },
        )
        assertEquals(1, clockReads) // Only the existing acknowledgement endpoint is sampled.
        assertEquals(DecodedAcknowledgement(100, frame.timestampUs, 1, null, null, null), ack)
    }

    @Test
    fun decodedAcknowledgementRetainsActualPixelTimestampAndRawNotice() = runBlocking {
        val notice = VideoFrame(1920, 1080, 41, byteArrayOf(), 7680, nativeSessionGeneration = 1)
        var reads = 0
        val ack = awaitDecodedAcknowledgement(
            flowOf(notice),
            7,
            false,
            readPixels = {
                assertEquals(41L, it.timestampUs)
                reads++
                PixelRead(7, 42)
            },
            monotonic = { 100 },
        )
        assertEquals(1, reads)
        assertEquals(42L, ack.sourceTimestampUs)
        assertEquals(41L, ack.noticeTimestampUs)
        assertEquals(41L, notice.timestampUs)
        assertEquals(ack, Json.decodeFromString<DecodedAcknowledgement>(Json.encodeToString(ack)))
    }

    @Test
    fun acknowledgementBeforeBatchFailsInsteadOfPassingWithNegativeLatency() {
        val early = DecodedAcknowledgement(100, 1_791_093_520_000_000, 0, 70, 90, 20)
        assertFailsWith<AssertionError> { measuredInputMillis(early, 101) }
        // Retain the complete failed acknowledgement, not a clamped or excluded sample.
        assertEquals(early, Json.decodeFromString<DecodedAcknowledgement>(Json.encodeToString(early)))
        assertEquals(0L, measuredInputMillis(early, 100))
    }

    private fun report(samples: Map<String, List<Long>>, enforceBudget: Boolean) {
        val exceeded = mutableListOf<String>()
        samples.forEach { (kind, values) ->
            val sorted = values.sorted()
            val p95 = sorted[(sorted.size * 95 / 100).coerceAtMost(sorted.lastIndex)]
            val claim = if (kind == "snapshot") "desktop_metadata_roundtrip" else "input_send_to_decoded_frame_including_pixel_read"
            println(
                "native_visual kind=$kind samples=${sorted.size} p50_ms=${sorted[sorted.size / 2]} " +
                    "p95_ms=$p95 max_ms=${sorted.last()} claim=$claim",
            )
            System.getenv("LUMINA_ACCEPTANCE_MAX_INPUT_P95_MS")?.toLong()?.let { limit ->
                if (enforceBudget && kind != "snapshot" && p95 > limit) exceeded.add("$kind decoded input p95 $p95 ms exceeded $limit ms")
            }
        }
        assertTrue(exceeded.isEmpty(), exceeded.joinToString("; "))
    }

    private suspend fun profileCommands(engine: LuminaProtocolEngine, markerReader: MarkerReader) {
        repeat(6) {
            val before = engine.fetchDesktopCompanion().getOrThrow()
            assertTrue(!before.locked && before.windows.any { it.focused && it.app == "com.lumina.visual.acceptance" })
            val expected = (requireNotNull(markerReader.latest?.let(markerReader::read)) + 1) % 256
            kotlinx.coroutines.coroutineScope {
                val concurrentRefresh = async { engine.fetchDesktopCompanion().getOrThrow() }
                val pixels = async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(3000) { engine.observeVideoFrames().first { markerReader.read(it) == expected } }
                    System.nanoTime()
                }
                val started = System.nanoTime()
                val response = engine.invokeDesktopActionCorrelated(
                    DesktopCompanionAction(type = "remote_key", target = "down", actionId = UUID.randomUUID().toString()),
                ).getOrThrow()
                val returned = System.nanoTime()
                assertTrue(response.snapshot.menu.isNotEmpty(), "Command replies must retain the complete menu")
                val visual = pixels.await()
                assertTrue(concurrentRefresh.await().menu.isNotEmpty())
                println(
                    "native_command roundtrip_ms=${(returned - started) / 1_000_000} " +
                        "decoded_ack_ms=${(visual - started) / 1_000_000} menu=${response.snapshot.menu.size} " +
                        "catalog_complete=${!response.snapshot.catalogUnchanged} operation_echo=${response.operationId != null}",
                )
            }
            delay(100)
        }
    }

    private suspend fun profileMenuLaunch(engine: LuminaProtocolEngine) {
        val label = System.getenv("LUMINA_ACCEPTANCE_MENU_LABEL") ?: return
        val snapshot = withTimeout(15_000) {
            var snapshot = engine.fetchDesktopCompanion().getOrThrow()
            while (snapshot.menu.none { it.label == label && it.action != null }) {
                delay(200)
                snapshot = engine.fetchDesktopCompanion().getOrThrow()
            }
            snapshot
        }
        val action = requireNotNull(snapshot.menu.single { it.label == label }.action).copy(actionId = UUID.randomUUID().toString())
        val started = System.nanoTime()
        val response = engine.invokeDesktopActionCorrelated(action).getOrThrow()
        val returned = System.nanoTime()
        assertTrue(response.snapshot.menu.any { it.label == label })
        assertTrue(response.operationId == action.actionId)
        withTimeout(5000) {
            var snapshot = response.snapshot
            while (snapshot.operation?.status == "running") {
                delay(100)
                snapshot = engine.fetchDesktopCompanion().getOrThrow()
            }
            assertTrue(snapshot.operation?.status == "succeeded", "Disposable app launch must complete")
        }
        println("native_menu roundtrip_ms=${(returned - started) / 1_000_000} launch_succeeded=true menu=${response.snapshot.menu.size}")
        assertTrue(returned - started < 1_000_000_000, "Installed-app launch must not wait for unrelated menu providers")
    }

    private suspend fun verifyPendingRenewal(bridge: RustEngineBridge, engine: LuminaProtocolEngine, markerReader: MarkerReader) =
        kotlinx.coroutines.coroutineScope {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var renewals = 0
            val lease = NativeControlLease(
                isCurrent = { engine.isConnected },
                request = { action ->
                    val response = companionJsonForAcceptance.decodeFromString<CompanionWireResponse>(
                        withContext(Dispatchers.IO) {
                            bridge.desktopCompanionRequest(companionJsonForAcceptance.encodeToString(action))
                        },
                    )
                    // Hold the second real confirmation on the client side.
                    // Input must use the previous confirmed TTL, not its mutex.
                    if (action.type == "control_lease_renew" && ++renewals == 2) {
                        entered.complete(Unit)
                        release.await()
                    }
                    response.requireAppliedSessionChange("control request")
                },
            )
            try {
                lease.ensure()
                withTimeout(15_000) { entered.await() }
                val desktop = engine.fetchDesktopCompanion().getOrThrow()
                assertTrue(!desktop.locked && desktop.windows.any { it.focused && it.app == "com.lumina.visual.acceptance" })
                val expected = (requireNotNull(markerReader.latest?.let(markerReader::read)) + 1) % 256
                val pixels = async(start = CoroutineStart.UNDISPATCHED) {
                    engine.observeVideoFrames().first { markerReader.read(it) == expected }
                }
                val started = System.nanoTime()
                withTimeout(750) {
                    lease.ensure()
                    withContext(Dispatchers.IO) {
                        for (event in listOf(
                            InputEvent.MouseMove(962, 701, 1920, 1080),
                            InputEvent.MouseButton(0, true),
                            InputEvent.MouseButton(0, false),
                        )) {
                            bridge.sendInput(bridge.serializeInput(event))
                        }
                    }
                    pixels.await()
                }
                println(
                    "native_pending_renewal decoded_ack_ms=${(System.nanoTime() - started) / 1_000_000} confirmation_still_held=${!release.isCompleted}",
                )
                assertTrue(!release.isCompleted)
            } finally {
                release.complete(Unit)
                lease.close()
            }
        }

    private val companionJsonForAcceptance = Json { ignoreUnknownKeys = true }

    private suspend fun profileWireCommand(bridge: RustEngineBridge, engine: LuminaProtocolEngine, markerReader: MarkerReader) =
        kotlinx.coroutines.coroutineScope {
            val before = engine.fetchDesktopCompanion().getOrThrow()
            assertTrue(!before.locked && before.windows.any { it.focused && it.app == "com.lumina.visual.acceptance" })
            val expected = (requireNotNull(markerReader.latest?.let(markerReader::read)) + 1) % 256
            val pixels = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(3000) { engine.observeVideoFrames().first { markerReader.read(it) == expected } }
            }
            val action = DesktopCompanionAction("remote_key", "down", UUID.randomUUID().toString())
                .scopedTo(before).acknowledgeCatalogFrom(before)
            val json = Json { ignoreUnknownKeys = true }
            val started = System.nanoTime()
            val wire = withContext(Dispatchers.IO) { bridge.desktopCompanionRequest(json.encodeToString(action)) }
            val returned = System.nanoTime()
            val response = json.decodeFromString<CompanionWireResponse>(wire)
            val raw = response.requireSupportedSnapshot()
            assertTrue(raw.catalogUnchanged, "An acknowledged stable command catalog must be omitted on the wire")
            assertTrue(raw.menu.isEmpty())
            assertTrue(raw.restoreCatalogFrom(before).menu == before.menu)
            assertTrue(response.operationId == action.actionId)
            pixels.await()
            println(
                "native_command_wire bytes=${wire.toByteArray().size} " +
                    "roundtrip_ms=${(returned - started) / 1_000_000} reused_catalog=true",
            )
            // Exercise the actual host replay cache with both complete and
            // projected retries. Neither retry may send the key a second time.
            for (hint in listOf(before.catalogRevision, null)) {
                val replayWire = withContext(Dispatchers.IO) {
                    bridge.desktopCompanionRequest(json.encodeToString(action.copy(knownCatalogRevision = hint)))
                }
                val replay = json.decodeFromString<CompanionWireResponse>(replayWire)
                val replaySnapshot = replay.requireSupportedSnapshot()
                assertTrue(replay.operationId == action.actionId)
                assertTrue(replaySnapshot.catalogUnchanged == (hint != null))
                assertTrue(replaySnapshot.restoreCatalogFrom(before).menu == before.menu)
                delay(100)
                assertTrue(markerReader.latest?.let(markerReader::read) == expected, "A command retry must not execute input twice")
            }
            println("native_command_replay attempts=2 executed_again=false complete_and_projected=true")
        }

    private suspend fun profileSnapshots(bridge: RustEngineBridge) {
        val json = Json { ignoreUnknownKeys = true }
        var previous: DesktopCompanionSnapshot? = null
        repeat(5) {
            val started = System.nanoTime()
            val wire = withContext(Dispatchers.IO) {
                bridge.desktopCompanionRequest(
                    json.encodeToString(DesktopCompanionAction(type = "snapshot").acknowledgeCatalogFrom(previous)),
                )
            }
            val returned = System.nanoTime()
            val raw = json.decodeFromString<CompanionWireResponse>(wire).requireSupportedSnapshot()
            val snapshot = raw.restoreCatalogFrom(previous)
            previous = snapshot
            val parsed = System.nanoTime()
            val icons = snapshot.windows.mapNotNull { it.icon } + snapshot.menu.mapNotNull { it.icon }
            val uniqueIcons = icons.filter { it.hash != null }.distinctBy { it.hash }
            println(
                "native_snapshot bytes=${wire.toByteArray().size} " +
                    "native_roundtrip_ms=${(returned - started) / 1_000_000} " +
                    "parse_ms=${(parsed - returned) / 1_000_000} " +
                    "windows=${snapshot.windows.size} menu=${snapshot.menu.size} menu_loading=${snapshot.menuLoading} " +
                    "icon_bytes=${icons.sumOf { it.dataBase64.length }} " +
                    "unique_icon_bytes=${uniqueIcons.sumOf { it.dataBase64.length }} " +
                    "unique_icons=${uniqueIcons.size} reused_catalog=${raw.catalogUnchanged}",
            )
        }
    }

    private class MarkerReader : AutoCloseable {
        var latest: VideoFrame? = null
        private var memory: Memory? = null
        private val nativePixels by lazy { DesktopNativeFrames.reader() }

        fun read(frame: VideoFrame): Int? = readPixels(frame)?.counter

        fun readPixels(frame: VideoFrame): PixelRead? {
            if (frame.width !in 100..7680 || frame.height !in 100..4320 || frame.format != PixelFormat.RGBA) return null
            val capacity = frame.width.toLong() * frame.height * 4
            if (memory?.size() != capacity) {
                memory?.close()
                memory = Memory(capacity)
            }
            val pixels = requireNotNull(memory)
            val copied = nativePixels.copy(
                frame.nativeSessionGeneration,
                frame.width,
                frame.height,
                frame.timestampUs,
                Pointer.nativeValue(pixels),
                capacity,
            ) ?: return null

            // Use the same native pixel transfer as Compose; sample ten pixels
            // from reused memory instead of copying full frames through JVM arrays.
            fun rgb(x: Double): IntArray? {
                val offset = (frame.height / 2L) * frame.width * 4 + (frame.width * x).toLong() * 4
                if (offset < 0 || offset + 3 >= capacity) return null
                return IntArray(3) { pixels.getByte(offset + it).toInt() and 255 }
            }
            for (x in listOf(0.1, 0.9)) {
                val p = rgb(x) ?: return null
                if (p[1] < 160 || p[0] > 80 || p[2] > 80) return null
            }
            var counter = 0
            repeat(8) { bit ->
                val p = rgb(0.2 + bit * 0.075) ?: return null
                if (p[0] > 160 && p[1] < 80 && p[2] < 80) {
                    counter = counter or (1 shl bit)
                } else if (!(p[2] > 160 && p[0] < 80 && p[1] < 80)) {
                    return null
                }
            }
            return PixelRead(counter, copied.timestampUs)
        }

        override fun close() {
            memory?.close()
            memory = null
        }
    }
}
