package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.Capability
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.Resolution
import com.lumina.domain.model.SessionRole
import com.lumina.domain.model.VideoCodec
import com.lumina.engine.protocol.LuminaProtocolEngine
import com.lumina.engine.rust.NativeLibraryLoader
import com.lumina.engine.rust.RustEngineBridge
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Explicit opt-in: real native engine, actual counters and restoration on the isolated test host. */
class NativeStreamPerformanceHostAcceptanceTest {
    @Test fun comparisonMeasuresBothModesAndRestoresTheWorkingStream() = runBlocking {
        val address = System.getenv("LUMINA_ACCEPTANCE_HOST")
        val identityDirectory = System.getenv("LUMINA_ACCEPTANCE_IDENTITY_DIR")
        assumeTrue("Requires an explicitly configured isolated native host", address != null && identityDirectory != null)
        val identity = Path.of(requireNotNull(identityDirectory))
        NativeLibraryLoader.ensureLoaded()
        val engine = LuminaProtocolEngine(RustEngineBridge())
        val backend = NativeStreamPerformanceBackend({ engine }, { true })
        val comparison = StreamPerformanceComparison(this, backend)
        val frames = AtomicInteger()
        val picture = launch(start = CoroutineStart.UNDISPATCHED) { engine.observeVideoFrames().collect { frames.incrementAndGet() } }
        var desktopRefresh: kotlinx.coroutines.Job? = null
        val caps = Capability(videoCodec = VideoCodec.H264, maxFps = 60, maxResolution = Resolution(1920, 1080), targetBitrateKbps = 12000)
        try {
            engine.connect(
                NegotiatedSession(
                    sessionId = "native-performance-${UUID.randomUUID()}",
                    role = SessionRole.VIEWER,
                    hostCapabilities = caps,
                    clientCapabilities = caps,
                    agreed = caps,
                    hostAddress = requireNotNull(address),
                    certPath = identity.resolve("cert.der").toString(),
                    e2eeCredential = Files.readString(identity.resolve("credential")).trim(),
                ),
            ).getOrThrow()
            val original = withTimeout(15_000) { backend.capabilities() }
            assertEquals(setOf("cpu", "gpu"), original.modes.map { it.id }.toSet())
            desktopRefresh = launch {
                while (true) {
                    engine.fetchDesktopCompanion().getOrThrow()
                    delay(2_000)
                }
            }
            comparison.start()
            val result = withTimeout(60_000) {
                comparison.state.first { it.phase in setOf(StreamPerformancePhase.Ready, StreamPerformancePhase.Failed) }
            }
            println(
                "native_performance phase=${result.phase} details=${result.errorDetails} results=${result.results} decoded=${frames.get()}",
            )
            assertEquals(StreamPerformancePhase.Ready, result.phase, result.errorDetails)
            assertEquals(2, result.results.size)
            assertTrue(result.results.all { it.error == null && (it.videoBytes ?: 0) > 0 && (it.framesPerSecond ?: 0.0) > 0 })
            assertEquals(original.config, backend.capabilities().config)
            assertTrue(frames.get() > 0, "Actual decoded media must continue through mode changes")
        } finally {
            comparison.stop()
            desktopRefresh?.cancel()
            picture.cancel()
            engine.disconnect().getOrThrow()
        }
    }
}
