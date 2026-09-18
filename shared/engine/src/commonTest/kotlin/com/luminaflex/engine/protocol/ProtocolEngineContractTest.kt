package com.luminaflex.engine.protocol

import com.luminaflex.domain.model.NegotiatedSession
import com.luminaflex.domain.model.StreamMetrics
import com.luminaflex.domain.model.StreamQualityProfiles
import com.luminaflex.domain.model.StreamingSettings
import com.luminaflex.domain.model.TransportType
import com.luminaflex.engine.rdp.RdpProtocolEngine
import com.luminaflex.engine.vnc.VncProtocolEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Common truthfulness contract for every active [ProtocolEngine] adapter. */
class ProtocolEngineContractTest {
    @Test
    fun default_optional_operations_fail_instead_of_reporting_success() = runBlocking {
        val engine = MinimalEngine()

        listOf(
            engine.selectDisplay(0),
            engine.sendCollaboratorCursor("participant", "name", 0.5f, 0.5f, true),
            engine.fetchDesktopCompanion(),
            engine.invokeDesktopAction(DesktopCompanionAction("snapshot")),
            engine.setDesktopVideoEnabled(true),
            engine.sendCurtain(true),
            engine.sendPowerAction(PowerAction.LOCK),
            engine.sendStreamConfig(1920, 1080, 4_000, 60, "srgb"),
            engine.sendPermissionRequest("input", "testing"),
            engine.sendPermissionResponse("input", granted = false, PermissionScope.ONCE),
            engine.listRemoteDirectory(),
            engine.downloadRemoteFile("remote.txt"),
            engine.uploadFileToRemote("local.txt", ""),
        ).forEach(::assertUnsupported)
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
        assertTrue(result.isFailure)
        assertIs<UnsupportedOperationException>(result.exceptionOrNull())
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
