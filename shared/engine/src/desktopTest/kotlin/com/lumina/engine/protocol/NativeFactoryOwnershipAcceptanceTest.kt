package com.lumina.engine.protocol

import com.lumina.domain.model.Capability
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.Resolution
import com.lumina.domain.model.SessionRole
import com.lumina.domain.model.TransportType
import com.lumina.domain.model.VideoCodec
import com.lumina.engine.rust.NativeLibraryLoader
import com.lumina.engine.rust.RustEngineBridge
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Opt-in real native ownership checks; no control lease or injected input. */
class NativeFactoryOwnershipAcceptanceTest {
    @Test
    fun factoryViewersKeepTheirOwnConfigurationAndDisconnect() = runBlocking {
        requireAcceptance()
        val factory = DefaultProtocolEngineFactory(RustEngineBridge())
        val firstCaps = capabilities(1920, 1080, 60)
        val secondCaps = capabilities(1280, 720, 30)
        val first = factory.create(TransportType.QUIC, firstCaps)
        val second = factory.create(TransportType.QUIC, secondCaps)
        try {
            first.connect(session(firstCaps)).getOrThrow()
            awaitProfile(first, 1920, 1080, 60)
            second.connect(session(secondCaps)).getOrThrow()
            awaitProfile(second, 1280, 720, 30)
            assertEquals(1920, first.captureScreenshot().getOrThrow().width, "Feature commands must use the first factory-owned viewer")
            assertEquals(1280, second.captureScreenshot().getOrThrow().width, "Feature commands must use the second factory-owned viewer")
            assertEquals(1920, performance(first).width, "The factory reused the replacement viewer's handle")
            first.sendStreamConfig(640, 360, 1000, 10, "SRGB").getOrThrow()
            awaitProfile(first, 640, 360, 10)
            assertEquals(1280, performance(second).width, "Configuration crossed viewer ownership")
            first.disconnect().getOrThrow()
            assertTrue(first.captureScreenshot().isFailure, "Retired features cannot fall back to another viewer")
            assertEquals(1280, second.captureScreenshot().getOrThrow().width)
            val picture = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(15_000) { second.observeVideoFrames().first { it.width == 960 && it.height == 540 } }
            }
            second.sendStreamConfig(960, 540, 2000, 30, "SRGB").getOrThrow()
            awaitProfile(second, 960, 540, 30)
            picture.await()
            println("native_factory_ownership independent_profiles=true retired_disconnect_isolated=true replacement_pixels=true")
        } finally {
            withContext(NonCancellable) {
                first.disconnect().getOrThrow()
                second.disconnect().getOrThrow()
            }
        }
    }

    @Test
    fun retiredNativeBridgeRejectsApplicationFacadeFallback() = runBlocking {
        requireAcceptance()
        val applicationBridge = RustEngineBridge()
        val retired = applicationBridge.newViewerBridge()
        val current = applicationBridge.newViewerBridge()
        val first = LuminaProtocolEngine(retired)
        val second = LuminaProtocolEngine(current)
        val caps = capabilities(1280, 720, 30)
        try {
            first.connect(session(caps)).getOrThrow()
            second.connect(session(caps)).getOrThrow()
            awaitProfile(second, 1280, 720, 30)
            first.disconnect().getOrThrow()
            assertFailsWith<IllegalStateException> { retired.sendStreamConfig(640, 360, 1000, 10, "SRGB") }
            assertEquals(1280, performance(second).width, "A retired bridge changed the active facade's viewer")
            println("native_bridge_ownership retired_command_rejected=true active_profile_preserved=true")
        } finally {
            withContext(NonCancellable) {
                first.disconnect().getOrThrow()
                second.disconnect().getOrThrow()
            }
        }
    }

    private fun requireAcceptance() {
        assumeTrue("Requires explicit view-only native factory acceptance", System.getenv("LUMINA_ACCEPTANCE_FACTORY_OWNERSHIP") == "1")
        requireNotNull(System.getenv("LUMINA_ACCEPTANCE_HOST"))
        requireNotNull(System.getenv("LUMINA_ACCEPTANCE_IDENTITY_DIR"))
        NativeLibraryLoader.ensureLoaded()
    }

    private fun capabilities(width: Int, height: Int, fps: Int) = Capability(
        videoCodec = VideoCodec.H264,
        maxResolution = Resolution(width, height),
        maxFps = fps,
        targetBitrateKbps = 12000,
    )

    private fun session(caps: Capability): NegotiatedSession {
        val identity = Path.of(requireNotNull(System.getenv("LUMINA_ACCEPTANCE_IDENTITY_DIR")))
        return NegotiatedSession(
            sessionId = "factory-ownership-${UUID.randomUUID()}",
            role = SessionRole.VIEWER,
            hostCapabilities = caps,
            clientCapabilities = caps,
            agreed = caps,
            hostAddress = requireNotNull(System.getenv("LUMINA_ACCEPTANCE_HOST")),
            certPath = identity.resolve("cert.der").toString(),
            e2eeCredential = Files.readString(identity.resolve("credential")).trim(),
        )
    }

    private suspend fun performance(engine: ProtocolEngine) = requireNotNull(
        engine.invokeDesktopAction(DesktopCompanionAction("snapshot", target = "stream_performance"))
            .getOrThrow().streamPerformance,
    )

    private suspend fun awaitProfile(engine: ProtocolEngine, width: Int, height: Int, fps: Int) = withTimeout(15_000) {
        while (true) {
            val report = performance(engine)
            if (report.width == width && report.height == height && report.fps == fps && report.encodedFrames > 0) return@withTimeout
            delay(25)
        }
    }
}
