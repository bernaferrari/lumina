package com.lumina.engine.sunshine

import com.lumina.domain.model.DiagnosticCodecStatus
import com.lumina.domain.model.DiagnosticFailureCode
import com.lumina.domain.model.DiagnosticFrameAgeState
import com.lumina.domain.model.DiagnosticRemedy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SunshineSessionTest {
    private class FakeBackend : SunshineSessionBackend<String> {
        private val openedState = MutableStateFlow(emptyList<String>())
        private val eventState = MutableStateFlow(emptyList<String>())
        val opened get() = openedState.value
        val events get() = eventState.value
        override suspend fun open(request: SunshineStreamRequest, surface: String): SunshineSessionConnection {
            eventState.update { it + "open:$surface" }
            openedState.update { it + surface }
            var first = true
            return object : SunshineSessionConnection {
                override suspend fun poll(): SunshineDecodedFrame? {
                    if (first) {
                        first = false
                        return SunshineDecodedFrame(100, 50)
                    }
                    delay(1_000)
                    return null
                }
                override suspend fun sendInput(event: SunshineInputEvent) = Unit
                override suspend fun close() {
                    delay(10)
                    eventState.update { it + "close:$surface" }
                }
            }
        }
    }

    @Test fun reportsOwnedResumeFailureAsBusyInsteadOfGenericStreamError() = runBlocking {
        val backend = object : SunshineSessionBackend<String> {
            override suspend fun open(request: SunshineStreamRequest, surface: String): SunshineSessionConnection =
                throw SunshineHostBusyException()
        }
        val session = SunshineSession(backend)
        session.attachSurface("a")
        session.start(request())
        waitFor { session.state.value.phase == SunshineStreamPhase.FAILED }
        assertEquals(
            "Sunshine has an active session that could not be resumed.",
            session.state.value.error,
        )
        assertEquals(SunshineSessionDiagnosticCode.HOST_BUSY, session.state.value.diagnostic?.code)
        assertEquals(SunshineSessionRecoveryState.RECONNECT_REQUIRED, session.state.value.recoveryState)
        assertEquals(DiagnosticFailureCode.HOST_BUSY, session.state.value.diagnosticReport?.recovery?.code)
        assertEquals(listOf(DiagnosticRemedy.RECONNECT), session.state.value.diagnosticReport?.recovery?.remedies)
        session.close()
    }

    @Test fun exposesSafeStructuredDiagnosticForBackendFailure() = runBlocking {
        val session = SunshineSession(object : SunshineSessionBackend<String> {
            override suspend fun open(request: SunshineStreamRequest, surface: String): SunshineSessionConnection =
                throw IllegalStateException("permission denied credential=top-secret endpoint=https://user:pass@example.invalid")
        })
        session.attachSurface("a")
        session.start(request())

        waitFor { session.state.value.phase == SunshineStreamPhase.FAILED }
        assertEquals(SunshineSessionDiagnosticCode.PERMISSION_REQUIRED, session.state.value.diagnostic?.code)
        assertEquals(SunshineSessionRecoveryState.PERMISSION_REQUIRED, session.state.value.recoveryState)
        assertEquals(DiagnosticFailureCode.PERMISSION_REQUIRED, session.state.value.diagnosticReport?.recovery?.code)
        assertEquals("Permission is required to use this session.", session.state.value.error)
        assertFalse(session.state.value.error.orEmpty().contains("top-secret"))
        assertFalse(session.state.value.error.orEmpty().contains("example.invalid"))
        session.close()
    }

    @Test fun videoStallRetainsItsCauseAndRetryAction() = runBlocking {
        val session = SunshineSession(object : SunshineSessionBackend<String> {
            override suspend fun open(request: SunshineStreamRequest, surface: String): SunshineSessionConnection =
                object : SunshineSessionConnection {
                    override suspend fun poll(): SunshineDecodedFrame? =
                        throw SunshineSessionFailure(SunshineSessionDiagnosticCode.VIDEO_STALLED)

                    override suspend fun sendInput(event: SunshineInputEvent) = Unit
                    override suspend fun close() = Unit
                }
        })
        session.attachSurface("desktop")
        session.start(request())
        waitFor { session.state.value.phase == SunshineStreamPhase.FAILED }
        assertEquals(SunshineSessionDiagnosticCode.VIDEO_STALLED, session.state.value.diagnostic?.code)
        assertEquals(SunshineSessionRecoveryState.RETRY_AVAILABLE, session.state.value.recoveryState)
        assertEquals(DiagnosticFailureCode.TIMEOUT, session.state.value.diagnosticReport?.recovery?.code)
        assertEquals("Video stopped arriving. Check the computer's connection and retry.", session.state.value.error)
        session.close()
    }

    private fun request() = SunshineStreamRequest("host", "identity", "h264")

    private suspend fun waitFor(check: () -> Boolean) = withTimeout(5_000) {
        while (!check()) delay(5)
    }

    @Test fun waitsForSurfaceBeforeOpening() = runBlocking {
        val backend = FakeBackend()
        val session = SunshineSession(backend)
        session.start(request())
        waitFor { session.state.value.phase == SunshineStreamPhase.WAITING_FOR_SURFACE }
        assertTrue(backend.opened.isEmpty())
        assertEquals(SunshineStreamPhase.WAITING_FOR_SURFACE, session.state.value.phase)
        session.attachSurface("a")
        waitFor { backend.opened == listOf("a") }
        session.close()
    }

    @Test fun responsiveLayoutReattachingTheSameSurfaceDoesNotRestartConnection() = runBlocking {
        val backend = FakeBackend()
        val session = SunshineSession(backend)
        session.start(request())
        session.attachSurface("a")
        waitFor { backend.opened.size == 1 }
        // Stacked/split breakpoint changes must preserve the native surface
        // identity; reapplying that attachment must not replace transport.
        session.attachSurface("a")
        delay(50)
        assertEquals(1, backend.opened.size)
        session.close()
    }

    @Test fun identicalStartCreatesRetryAttempt() = runBlocking {
        val backend = FakeBackend()
        val session = SunshineSession(backend)
        session.attachSurface("a")
        session.start(request())
        waitFor { backend.opened.size == 1 }
        session.start(request())
        waitFor { backend.opened.size == 2 }
        session.close()
    }

    @Test fun replacementClosesOldConnectionBeforeOpeningNew() = runBlocking {
        val backend = FakeBackend()
        val session = SunshineSession(backend)
        session.attachSurface("a")
        session.start(request())
        waitFor { backend.opened.size == 1 }
        session.attachSurface("b")
        waitFor { backend.opened.size == 2 }
        assertTrue(backend.events.indexOf("close:a") < backend.events.indexOf("open:b"))
        session.close()
    }

    @Test fun staleDetachDoesNotRemoveReplacement() = runBlocking {
        val backend = FakeBackend()
        val session = SunshineSession(backend)
        session.attachSurface("a")
        session.start(request())
        waitFor { backend.opened.size == 1 }
        session.attachSurface("b")
        session.detachSurface("a")
        waitFor { backend.opened.size == 2 && session.state.value.phase == SunshineStreamPhase.STREAMING }
        assertEquals(SunshineStreamPhase.STREAMING, session.state.value.phase)
        assertEquals(2, backend.opened.size)
        session.close()
    }

    @Test fun closePreventsStart() = runBlocking<Unit> {
        val session = SunshineSession(FakeBackend())
        session.close()
        assertFailsWith<IllegalStateException> { session.start(request()) }
    }

    @Test fun retainsCpuFrameForScreenshotCapture() = runBlocking {
        val pixels = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val session = SunshineSession(object : SunshineSessionBackend<String> {
            override suspend fun open(request: SunshineStreamRequest, surface: String): SunshineSessionConnection =
                object : SunshineSessionConnection {
                    private var delivered = false

                    override suspend fun poll(): SunshineDecodedFrame? {
                        if (delivered) {
                            delay(1_000)
                            return null
                        }
                        delivered = true
                        return SunshineDecodedFrame(2, 1, rgba = pixels, stride = 8)
                    }

                    override suspend fun sendInput(event: SunshineInputEvent) = Unit
                    override suspend fun close() = Unit
                }
        })
        session.attachSurface("desktop")
        session.start(request())
        waitFor { session.state.value.phase == SunshineStreamPhase.STREAMING }

        assertEquals(DiagnosticCodecStatus.AVAILABLE, session.state.value.diagnosticReport?.codec?.status)
        assertEquals(DiagnosticFrameAgeState.FRESH, session.state.value.diagnosticReport?.frame?.state)
        val screenshot = assertNotNull(session.state.value.lastFrame)
        assertEquals(2, screenshot.width)
        assertEquals(1, screenshot.height)
        assertEquals(8, screenshot.stride)
        assertContentEquals(pixels, screenshot.rgba)
        session.close()
    }

    @Test fun nativeFramesKeepScreenshotAndRgbaFallbackRemainsSticky() = runBlocking {
        val firstPixels = byteArrayOf(1, 2, 3, 4)
        val fallbackPixels = byteArrayOf(5, 6, 7, 8)
        val resumeFallback = CompletableDeferred<Unit>()
        val session = SunshineSession(object : SunshineSessionBackend<String> {
            override suspend fun open(request: SunshineStreamRequest, surface: String): SunshineSessionConnection =
                object : SunshineSessionConnection {
                    private var polls = 0

                    override suspend fun poll(): SunshineDecodedFrame? = when (++polls) {
                        1 -> SunshineDecodedFrame(1, 1, rgba = firstPixels)
                        2 -> SunshineDecodedFrame(1, 1)
                        3 -> {
                            resumeFallback.await()
                            SunshineDecodedFrame(1, 1, rgba = fallbackPixels, nativePresentationFallback = true)
                        }
                        4 -> SunshineDecodedFrame(1, 1, rgba = fallbackPixels)
                        else -> {
                            delay(1_000)
                            null
                        }
                    }

                    override suspend fun sendInput(event: SunshineInputEvent) = Unit
                    override suspend fun close() = Unit
                }
        })
        session.attachSurface("desktop")
        session.start(request())
        waitFor { session.state.value.decodedFrames == 2L }
        assertContentEquals(firstPixels, assertNotNull(session.state.value.lastFrame).rgba)
        resumeFallback.complete(Unit)
        waitFor { session.state.value.decodedFrames == 4L }
        assertTrue(session.state.value.nativePresentationFallback)
        assertContentEquals(fallbackPixels, assertNotNull(session.state.value.lastFrame).rgba)
        session.close()
    }

    @Test fun nativeInputFailureBecomesAnActionableSessionFailure() = runBlocking {
        val session = SunshineSession(object : SunshineSessionBackend<String> {
            override suspend fun open(request: SunshineStreamRequest, surface: String): SunshineSessionConnection =
                object : SunshineSessionConnection {
                    var first = true

                    override suspend fun poll(): SunshineDecodedFrame? {
                        if (first) {
                            first = false
                            return SunshineDecodedFrame(100, 50)
                        }
                        delay(1_000)
                        return null
                    }

                    override suspend fun sendInput(event: SunshineInputEvent): Unit = error("native input queue is unavailable")

                    override suspend fun close() = Unit
                }
        })
        session.attachSurface("desktop")
        session.start(request())
        waitFor { session.state.value.phase == SunshineStreamPhase.STREAMING }

        session.sendInput(SunshineInputEvent.Button(button = 1, pressed = true))
        waitFor { session.state.value.phase == SunshineStreamPhase.FAILED }
        assertEquals(SunshineSessionDiagnosticCode.INPUT_FAILURE, session.state.value.diagnostic?.code)
        assertEquals(SunshineSessionRecoveryState.RECONNECT_REQUIRED, session.state.value.recoveryState)
        assertEquals("Remote input stopped. Reconnect to try again.", session.state.value.error)
        session.close()
    }
}
