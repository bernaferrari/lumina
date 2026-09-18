package com.luminaflex.engine.protocol

import com.luminaflex.domain.model.NegotiatedSession
import com.luminaflex.domain.model.TransportType
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.emptyFlow
import kotlin.test.Test
import kotlin.test.assertTrue

class ProtocolEngineDefaultsTest {
    @Test
    fun unsupported_operations_fail_closed_instead_of_reporting_success() = runBlocking {
        val engine = StubEngine()

        assertUnsupported(engine.selectDisplay(0))
        assertUnsupported(engine.sendCurtain(true))
        assertUnsupported(engine.sendStreamConfig(1920, 1080, 4_000, 30, "srgb"))
        assertUnsupported(engine.sendPermissionRequest("clipboard", "needed"))
        assertUnsupported(engine.sendPermissionResponse("clipboard", true, PermissionScope.ONCE))
        assertUnsupported(engine.uploadFileToRemote("/tmp/file", "/remote"))
    }

    private fun assertUnsupported(result: Result<*>) {
        assertTrue(result.exceptionOrNull() is UnsupportedOperationException)
    }

    private class StubEngine : ProtocolEngine {
        override val transport = TransportType.RELAY
        override val isConnected = false
        override suspend fun connect(session: NegotiatedSession) = Result.success(Unit)
        override suspend fun disconnect() = Result.success(Unit)
        override fun observeVideoFrames() = emptyFlow<VideoFrame>()
        override fun observeMetrics() = emptyFlow<com.luminaflex.domain.model.StreamMetrics>()
        override suspend fun sendInputEvent(event: InputEvent) = Result.success(Unit)
        override suspend fun sendClipboard(data: ClipboardPayload) = Result.success(Unit)
        override suspend fun requestFileTransfer(request: FileTransferRequest) =
            Result.success(FileTransferHandle("test", 0))
        override suspend fun startAudio() = Result.success(Unit)
        override suspend fun stopAudio() = Result.success(Unit)
        override suspend fun sendAudioFrame(frame: AudioFrame) = Result.success(Unit)
    }
}
