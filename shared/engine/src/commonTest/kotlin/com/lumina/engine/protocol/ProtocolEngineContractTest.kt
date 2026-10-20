package com.lumina.engine.protocol

import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.StreamQualityProfiles
import com.lumina.domain.model.StreamingSettings
import com.lumina.domain.model.TransportType
import com.lumina.engine.rdp.RdpProtocolEngine
import com.lumina.engine.rdp.RdpUploadBackend
import com.lumina.engine.rdp.RdpUploadTarget
import com.lumina.engine.rdp.resolveRdpUploadTarget
import com.lumina.engine.rust.RustEngineBridge
import com.lumina.engine.vnc.VncProtocolEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Common truthfulness contract for every active [ProtocolEngine] adapter. */
class ProtocolEngineContractTest {
    @Test
    fun default_optional_operations_fail_instead_of_reporting_success() = runBlocking {
        val engine = MinimalEngine()
        assertFalse(engine.supportsSwitchSides)
        assertFalse(engine.supportsSessionTransfer)

        listOf(
            engine.selectDisplay(0),
            engine.sendCollaboratorCursor("participant", "name", 0.5f, 0.5f, true),
            engine.fetchDesktopCompanion(),
            engine.invokeDesktopAction(DesktopCompanionAction("snapshot")),
            engine.setDesktopVideoEnabled(true),
            engine.setReverseScroll(true),
            engine.sendPowerAction(PowerAction.LOCK),
            engine.sendStreamConfig(1920, 1080, 4_000, 60, "srgb"),
            engine.sendPermissionRequest("input", "testing"),
            engine.sendPermissionResponse("input", granted = false, PermissionScope.ONCE),
            engine.requestSwitchSides(),
            engine.sendSessionTransfer("transfer", "from", "to", null),
            engine.listRemoteDirectory(),
            engine.downloadRemoteFile("remote.txt"),
            engine.uploadFileToRemote("local.txt", ""),
        ).forEach(::assertUnsupported)
    }

    @Test
    fun peer_actions_require_explicit_current_companion_advertisement() {
        val cache = CompanionSnapshotCache()
        cache.reset(1)
        val request = cache.begin(1)
        val snapshot = cache.complete(
            request,
            DesktopCompanionSnapshot(
                schema = 1,
                supported = true,
                videoEnabled = true,
                capabilities = listOf(SWITCH_SIDES_CAPABILITY, SESSION_TRANSFER_CAPABILITY),
            ),
        )
        assertTrue(snapshot.supportsSessionAction(SWITCH_SIDES_CAPABILITY))
        assertTrue(snapshot.supportsSessionAction(SESSION_TRANSFER_CAPABILITY))
        assertFalse(snapshot.copy(supported = false).supportsSessionAction(SWITCH_SIDES_CAPABILITY))
        assertFalse(snapshot.copy(capabilities = emptyList()).supportsSessionAction(SESSION_TRANSFER_CAPABILITY))
        cache.reset(2)
        assertNull(cache.current(), "A replacement host cannot inherit the previous peer's advertisement")
    }

    @Test
    fun vnc_and_rdp_audio_operations_fail_as_a_unit() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        try {
            val frame = AudioFrame(ByteArray(0), sampleRate = 48_000, channels = 2, timestampUs = 0)
            listOf(
                VncProtocolEngine(scope = scope).startAudio(),
                VncProtocolEngine(scope = scope).stopAudio(),
                VncProtocolEngine(scope = scope).sendAudioFrame(frame),
                RdpProtocolEngine(scope).startAudio(),
                RdpProtocolEngine(scope).stopAudio(),
                RdpProtocolEngine(scope).sendAudioFrame(frame),
            ).forEach(::assertUnsupported)
        } finally {
            scope.cancel()
        }
    }

    /**
     * The three native-adapter tests need the real UniFFI library. Host-test
     * environments without a loadable native library (fresh checkouts on
     * macOS/CI, where only the Android JNI artifacts are committed) skip them
     * instead of failing; desktopTest and CI-with-native load them normally.
     */
    private val nativeEngines: List<ProtocolEngine>? by lazy {
        runCatching {
            listOf(
                LuminaProtocolEngine(RustEngineBridge(), TransportType.QUIC),
                LuminaProtocolEngine(RustEngineBridge(), TransportType.MOQ),
                WebRtcProtocolEngine(RustEngineBridge()),
            )
        }.onFailure {
            println("NOTE: native FFI library unavailable here; native-adapter contract tests skipped (${it::class.simpleName})")
        }.getOrNull()
    }

    @Test
    fun active_vnc_and_rdp_adapters_fail_closed_before_connect() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val vnc = VncProtocolEngine(scope = scope)
        val rdp = RdpProtocolEngine(scope)
        try {
            // Display selection is implemented by both adapters, so a disconnected
            // engine must report unavailable state rather than claim success.
            assertUnavailable(vnc.selectDisplay(0))
            assertUnavailable(rdp.selectDisplay(0))
            assertUnavailable(vnc.sendClipboard(ClipboardPayload(text = "clipboard")))
            assertUnavailable(rdp.sendClipboard(ClipboardPayload(text = "clipboard")))
            assertUnavailable(vnc.listRemoteDirectory())
            assertUnavailable(rdp.listRemoteDirectory())
            // VNC file downloads require SSH SFTP; the legacy unconfirmed QUIC file
            // channel is explicitly unsupported, even before connection.
            assertUnsupported(vnc.downloadRemoteFile("remote.txt"))
            assertUnavailable(rdp.downloadRemoteFile("remote.txt"))

            assertUnsupported(vnc.sendStreamConfig(1920, 1080, 4_000, 60, "srgb"))
            assertUnsupported(rdp.sendStreamConfig(1920, 1080, 4_000, 60, "srgb"))
            assertUnsupported(vnc.sendPermissionRequest("input", "testing"))
            assertUnsupported(rdp.sendPermissionRequest("input", "testing"))
            assertUnsupported(vnc.sendPermissionResponse("input", false, PermissionScope.ONCE))
            assertUnsupported(rdp.sendPermissionResponse("input", false, PermissionScope.ONCE))

            // VNC file uploads also require SSH SFTP; no legacy QUIC fallback
            // may drop the selected destination or claim saved-file completion.
            assertUnsupported(vnc.uploadFileToRemote("local.txt", "share:/target"))
            // RDP accepts only directory identities it advertises in listings.
            assertUnsupported(rdp.uploadFileToRemote("local.txt", "unqualified-target"))
            assertUnsupported(rdp.requestFileTransfer(FileTransferRequest("remote.txt", TransferDirection.DOWNLOAD)))
            assertUnavailable(rdp.uploadFileToRemote("local.txt", "share:"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun native_adapters_keep_permission_operations_explicitly_unsupported() = runBlocking {
        val engines = nativeEngines ?: return@runBlocking

        engines.forEach { engine ->
            assertUnsupported(engine.sendPermissionRequest("input", "testing"))
            assertUnsupported(engine.sendPermissionResponse("input", false, PermissionScope.ONCE))
        }
    }

    @Test
    fun native_adapters_reject_state_changing_actions_before_connection() = runBlocking {
        val luminaEngines = nativeEngines ?: return@runBlocking

        luminaEngines.forEach { engine ->
            listOf(
                engine.selectDisplay(0),
                engine.sendStreamConfig(1920, 1080, 4_000, 60, "srgb"),
                engine.requestFileTransfer(FileTransferRequest("local.txt", TransferDirection.UPLOAD)),
                engine.sendCollaboratorCursor("participant", "name", 0.5f, 0.5f, true),
                engine.sendInputEvent(InputEvent.MouseMove(1, 1)),
                engine.sendTextInput("text"),
                engine.sendPasteText("text"),
                engine.sendClipboard(ClipboardPayload(text = "text")),
                engine.sendPowerAction(PowerAction.LOCK),
                engine.startAudio(),
                engine.stopAudio(),
                engine.sendAudioFrame(AudioFrame(ByteArray(0), 48_000, 2, 0)),
            ).forEach { result ->
                assertUnavailable(result)
            }
            // QUIC and WebRTC now implement file browsing through their exact owned
            // native session. Before connection they fail as unavailable, not unsupported.
            assertUnavailable(engine.listRemoteDirectory())
            assertUnavailable(engine.downloadRemoteFile("remote.txt"))
            assertUnavailable(engine.uploadFileToRemote("local.txt", "remote"))
        }
    }

    @Test
    fun native_scroll_configuration_fails_before_connect() = runBlocking {
        val engine = nativeEngines?.firstOrNull { it.transport == TransportType.QUIC } ?: return@runBlocking
        assertUnavailable(engine.setReverseScroll(true))
    }

    @Test
    fun native_upload_directory_default_never_turns_a_dropped_request_into_success() = runBlocking {
        val engines = nativeEngines ?: return@runBlocking

        engines.forEach { engine ->
            assertTrue(engine.uploadFileToRemote("local.txt", "remote").isFailure)
        }
    }

    @Test
    fun rdp_upload_targets_preserve_advertised_directory_identity() {
        assertEquals(RdpUploadTarget(RdpUploadBackend.SHARE, ""), resolveRdpUploadTarget(""))
        assertEquals(RdpUploadTarget(RdpUploadBackend.SHARE, "nested/folder"), resolveRdpUploadTarget("share:/nested/folder"))
        assertEquals(RdpUploadTarget(RdpUploadBackend.WINDOWS_SFTP, "Users/remote"), resolveRdpUploadTarget("windows:/Users/remote"))
        assertNull(resolveRdpUploadTarget("nested/folder"))
    }

    @Test
    fun legacy_capability_profiles_do_not_advertise_audio_or_collaboration() {
        val vnc = StreamQualityProfiles.vncClientCapability()
        val rdp = StreamQualityProfiles.rdpClientCapability()
        val native = StreamQualityProfiles.clientCapability(StreamingSettings(), TransportType.QUIC)
        val webRtc = StreamQualityProfiles.clientCapability(StreamingSettings(), TransportType.WEBRTC)

        listOf(vnc, rdp).forEach { capability ->
            assertFalse(capability.bidirectionalAudio)
            assertFalse(capability.bidirectionalVideo)
            assertFalse(capability.clipboardFiles)
            assertFalse(capability.collaboration)
            assertFalse(capability.recording)
            assertFalse(capability.printing)
            assertFalse(capability.e2ee)
        }
        listOf(native, webRtc).forEach { capability ->
            assertTrue(capability.bidirectionalAudio)
            assertTrue(capability.fileTransfer)
            assertTrue(capability.clipboardFiles)
            assertTrue(capability.collaboration)
            assertTrue(capability.e2ee)
        }
    }

    private fun assertUnsupported(result: Result<*>) {
        assertIs<UnsupportedProtocolOperation>(result.exceptionOrNull())
    }

    private fun assertUnavailable(result: Result<*>) {
        assertIs<UnavailableProtocolOperation>(result.exceptionOrNull())
    }

    private class MinimalEngine : ProtocolEngine {
        override val transport = TransportType.QUIC
        override val isConnected = false
        override suspend fun connect(session: NegotiatedSession): Result<Unit> = Result.success(Unit)
        override suspend fun disconnect(): Result<Unit> = Result.success(Unit)
        override fun observeVideoFrames(): Flow<VideoFrame> = emptyFlow()
        override fun observeMetrics(): Flow<StreamMetrics> = emptyFlow()
        override suspend fun sendInputEvent(event: InputEvent): Result<Unit> = Result.success(Unit)
        override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> = Result.success(Unit)
        override suspend fun requestFileTransfer(request: FileTransferRequest): Result<FileTransferHandle> =
            Result.success(FileTransferHandle("test", 0))
        override suspend fun startAudio(): Result<Unit> = Result.success(Unit)
        override suspend fun stopAudio(): Result<Unit> = Result.success(Unit)
        override suspend fun sendAudioFrame(frame: AudioFrame): Result<Unit> = Result.success(Unit)
    }
}
