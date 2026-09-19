package com.luminaflex.ui.viewmodel.session

import com.luminaflex.domain.model.NegotiatedSession
import com.luminaflex.domain.model.StreamMetrics
import com.luminaflex.domain.model.TransportType
import com.luminaflex.domain.security.SessionPermissions
import com.luminaflex.engine.protocol.AudioFrame
import com.luminaflex.engine.protocol.ClipboardPayload
import com.luminaflex.engine.protocol.FileTransferHandle
import com.luminaflex.engine.protocol.FileTransferRequest
import com.luminaflex.engine.protocol.InputEvent
import com.luminaflex.engine.protocol.ProtocolEngine
import com.luminaflex.engine.protocol.VideoFrame
import com.luminaflex.ui.components.RemoteTextDeliveryMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionInputActionsTest {
    @Test
    fun textSerialization_preservesUnicode_andRejectsMalformedOrUnsafePayloads() = runBlocking {
        val engine = RecordingProtocolEngine()
        val actions = SessionInputActions()

        assertTrue(isValidSessionText("Olá 👋🏽\n世界"))
        actions.sendText(engine, "Olá 👋🏽\n世界", RemoteTextDeliveryMode.TYPE, fullControl())
        assertEquals(listOf<InputEvent>(InputEvent.Text("Olá 👋🏽\n世界")), engine.events)

        val beforeInvalid = engine.events.toList()
        assertNull(actions.sendText(engine, "nul\u0000byte", RemoteTextDeliveryMode.TYPE, fullControl()))
        assertNull(actions.sendText(engine, "\uD800", RemoteTextDeliveryMode.TYPE, fullControl()))
        assertNull(actions.sendText(engine, "\uDC00", RemoteTextDeliveryMode.PASTE, fullControl()))
        actions.sendEvent(engine, InputEvent.PasteText("\uD800"), fullControl())
        assertEquals(beforeInvalid, engine.events)
    }

    @Test
    fun textSerialization_mirrorsTheBoundedUtf8WireLimit() = runBlocking {
        val engine = RecordingProtocolEngine()
        val actions = SessionInputActions()
        val accepted = "a".repeat(MAX_SESSION_TEXT_BYTES)
        val rejected = "a".repeat(MAX_SESSION_TEXT_BYTES + 1)
        val acceptedUnicode = "é".repeat(MAX_SESSION_TEXT_BYTES / 2)
        val rejectedUnicode = acceptedUnicode + "é"

        assertTrue(isValidSessionText(accepted))
        assertFalse(isValidSessionText(rejected))
        assertTrue(isValidSessionText(acceptedUnicode))
        assertFalse(isValidSessionText(rejectedUnicode))
        actions.sendText(engine, accepted, RemoteTextDeliveryMode.PASTE, fullControl())
        assertNull(actions.sendText(engine, rejected, RemoteTextDeliveryMode.PASTE, fullControl()))
        assertEquals(listOf<InputEvent>(InputEvent.PasteText(accepted)), engine.events)
    }

    @Test
    fun inputSerialization_isPermissionAware_beforeValidationAndTransport() = runBlocking {
        val engine = RecordingProtocolEngine()
        val actions = SessionInputActions()

        actions.sendText(engine, "valid", RemoteTextDeliveryMode.TYPE, deniedInput())
        actions.sendEvent(engine, InputEvent.Key(65, pressed = true), deniedInput())
        actions.sendImeCommit(engine, "valid", deniedInput())

        assertTrue(engine.events.isEmpty())
    }

    private fun fullControl() = SessionPermissions.FullControl

    private fun deniedInput() = SessionPermissions(canInput = false)

    private class RecordingProtocolEngine : ProtocolEngine {
        override val transport: TransportType = TransportType.QUIC
        override val isConnected: Boolean = true
        val events = mutableListOf<InputEvent>()

        override suspend fun connect(session: NegotiatedSession): Result<Unit> = Result.success(Unit)

        override suspend fun disconnect(): Result<Unit> = Result.success(Unit)

        override fun observeVideoFrames(): Flow<VideoFrame> = emptyFlow()

        override fun observeMetrics(): Flow<StreamMetrics> = emptyFlow()

        override suspend fun sendInputEvent(event: InputEvent): Result<Unit> {
            events += event
            return Result.success(Unit)
        }

        override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> = Result.success(Unit)

        override suspend fun requestFileTransfer(request: FileTransferRequest): Result<FileTransferHandle> =
            Result.success(FileTransferHandle(id = "test", totalBytes = 0))

        override suspend fun startAudio(): Result<Unit> = Result.success(Unit)

        override suspend fun stopAudio(): Result<Unit> = Result.success(Unit)

        override suspend fun sendAudioFrame(frame: AudioFrame): Result<Unit> = Result.success(Unit)
    }
}
