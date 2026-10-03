package com.lumina.engine.protocol

import com.lumina.domain.model.Capability
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.Resolution
import com.lumina.domain.model.SessionRole
import com.lumina.domain.model.VideoCodec
import com.lumina.engine.rust.NativeLibraryLoader
import com.lumina.engine.rust.RustEngineBridge
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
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
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Opt-in real app engine acceptance. Credentials stay in a private external directory. */
class NativeHostAcceptanceTest {
    @Test
    fun pinnedNativeLanCandidateConnectsDespiteAnUnavailableSavedAddress() = runBlocking {
        val address = System.getenv("LUMINA_ACCEPTANCE_HOST")
        val identityDirectory = System.getenv("LUMINA_ACCEPTANCE_IDENTITY_DIR")
        assumeTrue("Requires an explicitly configured native LAN host", address != null && identityDirectory != null)
        val identity = Path.of(requireNotNull(identityDirectory))
        NativeLibraryLoader.ensureLoaded()
        val caps = Capability(videoCodec = VideoCodec.H264)
        val engine = LuminaProtocolEngine(RustEngineBridge())
        try {
            val started = System.nanoTime()
            engine.connectDesktopCompanion(
                NegotiatedSession(
                    sessionId = "native-route-${UUID.randomUUID()}", role = SessionRole.VIEWER,
                    hostCapabilities = caps, clientCapabilities = caps, agreed = caps,
                    hostAddress = "127.0.0.1:1",
                    hostAddressCandidates = listOf("127.0.0.1:1", requireNotNull(address)),
                    hostCertB64 = java.util.Base64.getEncoder().encodeToString(Files.readAllBytes(identity.resolve("cert.der"))),
                    e2eeCredential = Files.readString(identity.resolve("credential")).trim(),
                ),
            ).getOrThrow()
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertTrue(engine.isConnected)
            assertTrue(engine.fetchDesktopCompanion().getOrThrow().supported)
            assertTrue(elapsedMs < 2500, "Unreachable saved address must not delay a verified LAN route: ${elapsedMs}ms")
            println("native_lan_candidate connected_ms=$elapsedMs authenticated_snapshot=true")
        } finally {
            engine.disconnect().getOrThrow()
        }
    }

    @Test
    fun nativeCursorMetadataArrivesIndependentlyAndClearsAcrossReconnect() = runBlocking {
        val address = System.getenv("LUMINA_ACCEPTANCE_HOST")
        val identityDirectory = System.getenv("LUMINA_ACCEPTANCE_IDENTITY_DIR")
        assumeTrue("Requires an explicitly configured cursor-capable native host", address != null && identityDirectory != null)
        val identity = Path.of(requireNotNull(identityDirectory))
        NativeLibraryLoader.ensureLoaded()
        val engine = LuminaProtocolEngine(RustEngineBridge())
        val caps = Capability(videoCodec = VideoCodec.H264, maxFps = 30, maxResolution = Resolution(1280, 720), targetBitrateKbps = 2000)
        try {
            repeat(2) {
                engine.connect(
                    NegotiatedSession(
                        sessionId = "native-cursor-${UUID.randomUUID()}",
                        role = SessionRole.VIEWER,
                        hostCapabilities = caps,
                        clientCapabilities = caps,
                        agreed = caps,
                        hostAddress = requireNotNull(address),
                        certPath = identity.resolve("cert.der").toString(),
                        e2eeCredential = Files.readString(identity.resolve("credential")).trim(),
                    ),
                ).getOrThrow()
                val cursor = requireNotNull(withTimeout(5000) { engine.observeRemoteCursor().first { it != null } })
                assertTrue(cursor.x.isFinite() && cursor.y.isFinite())
                assertTrue(cursor.shape.width in 1..256 && cursor.shape.height in 1..256)
                assertEquals(cursor.shape.width * cursor.shape.height * 4, cursor.shape.rgba.size)
                val visiblePixels = cursor.shape.rgba.indices.step(4).count { i -> cursor.shape.rgba[i + 3].toInt() and 255 != 0 }
                println("native_cursor attempt=$it image=${cursor.shape.width}x${cursor.shape.height} visible_pixels=$visiblePixels")
                engine.disconnect().getOrThrow()
                assertEquals(null, engine.observeRemoteCursor().first(), "Disconnect must clear the preceding session image")
            }
        } finally {
            engine.disconnect().getOrThrow()
        }
    }

    @Test
    fun nativeKeyboardOwnershipRenewsWithoutInputTraffic() = runBlocking {
        val address = System.getenv("LUMINA_ACCEPTANCE_HOST")
        val identityDirectory = System.getenv("LUMINA_ACCEPTANCE_IDENTITY_DIR")
        assumeTrue("Requires an explicitly configured isolated native host", address != null && identityDirectory != null)
        val identity = Path.of(requireNotNull(identityDirectory))
        NativeLibraryLoader.ensureLoaded()
        val engine = LuminaProtocolEngine(RustEngineBridge())
        val caps = Capability(videoCodec = VideoCodec.H264, maxFps = 30, maxResolution = Resolution(1280, 720), targetBitrateKbps = 2000)
        try {
            engine.connect(
                NegotiatedSession(
                    sessionId = "native-keyboard-${UUID.randomUUID()}",
                    role = SessionRole.VIEWER,
                    hostCapabilities = caps,
                    clientCapabilities = caps,
                    agreed = caps,
                    hostAddress = requireNotNull(address),
                    certPath = identity.resolve("cert.der").toString(),
                    e2eeCredential = Files.readString(identity.resolve("credential")).trim(),
                ),
            ).getOrThrow()
            // F24 is observed on only this host's virtual device by native-input-probe.py.
            // Do not click or type into whichever personal application is currently focused.
            engine.sendInputEvent(InputEvent.MouseMove(13, 17, 1280, 720)).getOrThrow()
            delay(2000)
            f24(engine)
            delay(31_000)
            f24(engine)
            delay(500)
            assertTrue(engine.isConnected)
            println("native_app_engine keyboard=sent_before_and_after_30s_lease_expiry")
        } finally {
            engine.disconnect().getOrThrow()
        }
    }

    @Test
    fun nativeSnapshotsDoNotBlockOnMenuChecks() = runBlocking {
        val address = System.getenv("LUMINA_ACCEPTANCE_HOST")
        val identityDirectory = System.getenv("LUMINA_ACCEPTANCE_IDENTITY_DIR")
        assumeTrue("Requires an explicitly configured isolated native host", address != null && identityDirectory != null)
        val identity = Path.of(requireNotNull(identityDirectory))
        NativeLibraryLoader.ensureLoaded()
        val caps = Capability(videoCodec = VideoCodec.H264)
        val engine = LuminaProtocolEngine(RustEngineBridge())
        try {
            engine.connectDesktopCompanion(
                NegotiatedSession(
                    sessionId = "native-snapshot-${UUID.randomUUID()}",
                    role = SessionRole.VIEWER,
                    hostCapabilities = caps,
                    clientCapabilities = caps,
                    agreed = caps,
                    hostAddress = requireNotNull(address),
                    certPath = identity.resolve("cert.der").toString(),
                    e2eeCredential = Files.readString(identity.resolve("credential")).trim(),
                ),
            ).getOrThrow()
            repeat(3) { attempt ->
                if (attempt > 0) delay(5100)
                val started = System.nanoTime()
                val snapshot = engine.fetchDesktopCompanion().getOrThrow()
                val elapsedMs = (System.nanoTime() - started) / 1_000_000
                println("native_snapshot attempt=$attempt latency_ms=$elapsedMs menu_items=${snapshot.menu.size}")
                assertTrue(snapshot.supported)
                assertTrue(elapsedMs < 750, "Menu metadata must not delay authoritative window state: ${elapsedMs}ms")
            }
        } finally {
            engine.disconnect().getOrThrow()
        }
    }

    @Test
    fun competingViewerCanReadAndControlTransfersAfterOwnerDisconnects() = runBlocking {
        val address = System.getenv("LUMINA_ACCEPTANCE_HOST")
        val identityDirectory = System.getenv("LUMINA_ACCEPTANCE_IDENTITY_DIR")
        assumeTrue("Requires an explicitly configured isolated native host", address != null && identityDirectory != null)
        val identity = Path.of(requireNotNull(identityDirectory))
        NativeLibraryLoader.ensureLoaded()
        val caps = Capability(videoCodec = VideoCodec.H264, maxFps = 30, maxResolution = Resolution(1280, 720), targetBitrateKbps = 2000)
        fun session() = NegotiatedSession(
            sessionId = "native-contention-${UUID.randomUUID()}",
            role = SessionRole.VIEWER,
            hostCapabilities = caps,
            clientCapabilities = caps,
            agreed = caps,
            hostAddress = requireNotNull(address),
            certPath = identity.resolve("cert.der").toString(),
            e2eeCredential = Files.readString(identity.resolve("credential")).trim(),
        )
        val owner = LuminaProtocolEngine(RustEngineBridge())
        val viewer = LuminaProtocolEngine(RustEngineBridge())
        try {
            owner.connectDesktopCompanion(session()).getOrThrow()
            // A cold configuration change must acquire ownership too, without preceding input.
            owner.setReverseScroll(false).getOrThrow()
            viewer.connectDesktopCompanion(session()).getOrThrow()
            assertTrue(viewer.fetchDesktopCompanion().getOrThrow().supported)
            assertIs<DeniedProtocolOperation>(viewer.sendInputEvent(InputEvent.MouseMove(17, 13, 1280, 720)).exceptionOrNull())
            assertTrue(viewer.fetchDesktopCompanion().getOrThrow().supported, "A busy control owner must not block reading")
            owner.disconnect().getOrThrow()
            delay(1250)
            viewer.sendInputEvent(InputEvent.MouseMove(17, 13, 1280, 720)).getOrThrow()
            println("native_app_engine contention=read_preserved disconnect_control_handoff=verified")
        } finally {
            owner.disconnect().getOrThrow()
            viewer.disconnect().getOrThrow()
        }
    }

    @Test
    fun realNativeClientControlsInputAcrossLeaseRenewalAndPausesSpeakerAudio() = runBlocking {
        val address = System.getenv("LUMINA_ACCEPTANCE_HOST")
        val identityDirectory = System.getenv("LUMINA_ACCEPTANCE_IDENTITY_DIR")
        assumeTrue("Requires an explicitly configured isolated native host", address != null && identityDirectory != null)
        val identity = Path.of(requireNotNull(identityDirectory))
        NativeLibraryLoader.ensureLoaded()
        val engine = LuminaProtocolEngine(RustEngineBridge())
        val caps = Capability(videoCodec = VideoCodec.H264, maxFps = 30, maxResolution = Resolution(1280, 720), targetBitrateKbps = 2000)
        val session = NegotiatedSession(
            sessionId = "native-acceptance-${UUID.randomUUID()}",
            role = SessionRole.VIEWER,
            hostCapabilities = caps,
            clientCapabilities = caps,
            agreed = caps,
            hostAddress = requireNotNull(address),
            certPath = identity.resolve("cert.der").toString(),
            e2eeCredential = Files.readString(identity.resolve("credential")).trim(),
        )
        val audioCount = AtomicInteger()
        val audio = launch {
            engine.observeRemoteAudio().collect { frame ->
                assertEquals(48_000, frame.sampleRate)
                assertEquals(2, frame.channels)
                assertEquals(3840, frame.samples.size, "Stereo 20ms PCM must retain both channels")
                audioCount.incrementAndGet()
            }
        }
        try {
            // Static desktops send only changed frames; subscribe before connect.
            val picture = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(15_000) { engine.observeVideoFrames().first { it.width == 1280 && it.height == 720 } }
            }
            withTimeout(15_000) { engine.connect(session).getOrThrow() }
            engine.startAudio().getOrThrow()
            // This is the production semantic path, which requires control ownership.
            engine.invokeDesktopAction(DesktopCompanionAction("remote_key", "escape")).getOrThrow()
            engine.sendStreamConfig(1280, 720, 2000, 30, "SRGB").getOrThrow()
            picture.await()
            withTimeout(10_000) { while (audioCount.get() < 5) delay(50) }
            engine.sendInputEvent(InputEvent.MouseMove(10, 10, 1280, 720)).getOrThrow()
            // Give the independent kernel input observer time to open this host's virtual device.
            delay(2000)
            engine.sendInputEvent(InputEvent.MouseMove(13, 17, 1280, 720)).getOrThrow()
            f24(engine)
            engine.setDesktopVideoEnabled(false).getOrThrow()
            delay(750)
            val pausedCount = audioCount.get()
            delay(1000)
            assertEquals(pausedCount, audioCount.get(), "Paused video must stop its speaker stream")
            engine.setDesktopVideoEnabled(true).getOrThrow()
            withTimeout(10_000) { while (audioCount.get() <= pausedCount + 5) delay(50) }
            // No input during this wait: renewal must be independent of keyboard traffic.
            delay(31_000)
            f24(engine)
            delay(500)
            assertTrue(engine.isConnected)
            println("native_app_engine video=720p input=sent_across_30s_expiry audio=pause_resume_verified")
        } finally {
            audio.cancel()
            engine.disconnect().getOrThrow()
        }
    }

    private suspend fun f24(engine: LuminaProtocolEngine) {
        engine.sendInputEvent(InputEvent.Key(0x87, true)).getOrThrow()
        delay(50)
        engine.sendInputEvent(InputEvent.Key(0x87, false)).getOrThrow()
    }
}
