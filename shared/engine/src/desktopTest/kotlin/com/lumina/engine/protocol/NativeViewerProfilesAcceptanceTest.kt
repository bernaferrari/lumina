package com.lumina.engine.protocol

import com.lumina.domain.model.Capability
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.Resolution
import com.lumina.domain.model.SessionRole
import com.lumina.domain.model.VideoCodec
import com.lumina.engine.rust.NativeLibraryLoader
import com.lumina.engine.rust.RustEngineBridge
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Two real app engines in separate JVMs: the native engine owns one session per process. */
class NativeViewerProfilesAcceptanceTest {
    @Test
    fun quality_and_performance_are_owned_by_each_viewer() {
        val classpath = System.getenv("LUMINA_ACCEPTANCE_VIEWER_CLASSPATH")
        assumeTrue("Requires a bounded moving native host and an exported test classpath", classpath != null)
        requireNotNull(System.getenv("LUMINA_ACCEPTANCE_HOST"))
        requireNotNull(System.getenv("LUMINA_ACCEPTANCE_IDENTITY_DIR"))
        val directory = Files.createTempDirectory("lumina-viewer-profiles-")
        val children = mutableListOf<Process>()
        fun start(role: String): Process {
            val command = listOf(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                requireNotNull(classpath),
                NativeViewerProfilesAcceptanceTest::class.java.name,
                role,
                directory.toString(),
            )
            return ProcessBuilder(command).redirectErrorStream(true)
                .redirectOutput(directory.resolve("$role.log").toFile()).start().also(children::add)
        }
        try {
            val primary = start("primary")
            runBlocking { awaitFile(directory.resolve("primary-ready"), primary) }
            val secondary = start("secondary")
            for ((role, child) in listOf("secondary" to secondary, "primary" to primary)) {
                assertTrue(child.waitFor(60, TimeUnit.SECONDS), "$role timed out; evidence: $directory")
                assertEquals(0, child.exitValue(), "$role failed: ${Files.readString(directory.resolve("$role.log"))}")
            }
            println("native_viewer_profiles independent_1080p60_and_720p30 low_640p10 recovery=passed evidence=$directory")
        } finally {
            children.forEach { child ->
                if (child.isAlive) {
                    child.destroy()
                    if (!child.waitFor(5, TimeUnit.SECONDS)) child.destroyForcibly().waitFor()
                }
            }
        }
    }

    companion object {
        private suspend fun awaitFile(path: Path, child: Process? = null) = withTimeout(20_000) {
            while (!Files.isRegularFile(path)) {
                check(child == null || child.isAlive) { "Viewer exited before ${path.fileName}; evidence: ${path.parent}" }
                delay(20)
            }
        }

        @JvmStatic
        fun main(args: Array<String>) = runBlocking {
            val primary = args[0] == "primary"
            val directory = Path.of(args[1])
            val identity = Path.of(requireNotNull(System.getenv("LUMINA_ACCEPTANCE_IDENTITY_DIR")))
            NativeLibraryLoader.ensureLoaded()
            val bridge = RustEngineBridge()
            val engine = LuminaProtocolEngine(bridge)
            val caps = Capability(
                videoCodec = VideoCodec.H264,
                maxResolution = if (primary) Resolution.HD_1080P else Resolution(1280, 720),
                maxFps = if (primary) 60 else 30,
                targetBitrateKbps = if (primary) 12000 else 2000,
            )
            val frames = AtomicInteger()
            val width = AtomicInteger()
            val height = AtomicInteger()
            val video = launch(start = CoroutineStart.UNDISPATCHED) {
                engine.observeVideoFrames().collect { frame ->
                    assertTrue(frame.width <= caps.maxResolution.width && frame.height <= caps.maxResolution.height)
                    if (primary) {
                        assertEquals(1920, frame.width, "Another viewer changed primary video")
                        assertEquals(1080, frame.height)
                    }
                    width.set(frame.width)
                    height.set(frame.height)
                    frames.incrementAndGet()
                }
            }
            suspend fun profile(w: Int, h: Int, fps: Int) = withTimeout(15_000) {
                while (true) {
                    val report = requireNotNull(
                        engine.invokeDesktopAction(DesktopCompanionAction("snapshot", target = "stream_performance"))
                            .getOrThrow().streamPerformance,
                    )
                    if (report.width == w &&
                        report.height == h &&
                        report.fps == fps &&
                        width.get() == w &&
                        height.get() == h &&
                        report.encodedFrames > 0
                    ) {
                        return@withTimeout report
                    }
                    delay(50)
                }
                @Suppress("UNREACHABLE_CODE")
                error("profile unavailable")
            }
            fun mark(name: String) {
                Files.writeString(directory.resolve(name), "ready")
            }
            try {
                engine.connect(
                    NegotiatedSession(
                        sessionId = "viewer-profile-${UUID.randomUUID()}",
                        role = SessionRole.VIEWER,
                        hostCapabilities = caps,
                        clientCapabilities = caps,
                        agreed = caps,
                        hostAddress = requireNotNull(System.getenv("LUMINA_ACCEPTANCE_HOST")),
                        certPath = identity.resolve("cert.der").toString(),
                        e2eeCredential = Files.readString(identity.resolve("credential")).trim(),
                    ),
                ).getOrThrow()
                if (primary) {
                    val baseline = profile(1920, 1080, 60)
                    // Hold the real input lease without injecting input. The
                    // secondary must still be able to change its own quality.
                    val json = Json { ignoreUnknownKeys = true }
                    val lease = json.decodeFromString<CompanionWireResponse>(
                        bridge.desktopCompanionRequest(
                            json.encodeToString(DesktopCompanionAction("control_lease_acquire", "{\"ttl_millis\":30000}")),
                        ),
                    )
                    lease.requireAppliedSessionChange("acceptance input lease")
                    mark("primary-ready")
                    for (stage in listOf("low", "restored")) {
                        awaitFile(directory.resolve("secondary-$stage"))
                        val before = frames.get()
                        delay(500)
                        val current = profile(1920, 1080, 60)
                        assertEquals(baseline.generation, current.generation, "Another viewer reconfigured primary encoder")
                        assertTrue(frames.get() > before + 5, "Primary video stopped")
                        mark("primary-$stage")
                    }
                    awaitFile(directory.resolve("secondary-closed"))
                    val before = frames.get()
                    delay(500)
                    profile(1920, 1080, 60)
                    assertTrue(frames.get() > before + 5, "Disconnecting another viewer stopped capture")
                } else {
                    profile(1280, 720, 30)
                    engine.sendStreamConfig(640, 360, 1000, 10, "SRGB").getOrThrow()
                    profile(640, 360, 10)
                    mark("secondary-low")
                    awaitFile(directory.resolve("primary-low"))
                    engine.sendStreamConfig(1280, 720, 2000, 30, "SRGB").getOrThrow()
                    profile(1280, 720, 30)
                    mark("secondary-restored")
                    awaitFile(directory.resolve("primary-restored"))
                    engine.disconnect().getOrThrow()
                    mark("secondary-closed")
                }
                println("viewer_profile role=${args[0]} frames=${frames.get()} independent=true")
            } finally {
                withContext(NonCancellable) {
                    video.cancelAndJoin()
                    engine.disconnect().getOrThrow()
                }
            }
        }
    }
}
