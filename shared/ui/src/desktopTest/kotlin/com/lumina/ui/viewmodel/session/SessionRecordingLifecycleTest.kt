package com.lumina.ui.viewmodel.session

import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.VideoFrame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionRecordingLifecycleTest {
    private class Capture {
        var host = ""
        var stopped = 0
        var limit = false
        val videoHosts = mutableListOf<String>()
        val audioHosts = mutableListOf<String>()
        val lifecycle = SessionRecordingLifecycle(
            startCapture = {
                host = it
                limit = false
            },
            writeVideo = { videoHosts += host },
            writeAudio = { audioHosts += host },
            sizeLimitReached = { limit },
            stopCapture = {
                stopped++
                "/recordings/$host"
            },
        )
    }

    private val frame = VideoFrame(1, 1, 1, ByteArray(4), 4)
    private val audio = AudioFrame(ByteArray(4), 48_000, 1, 1)

    @Test fun delayedExportOfRetiredCaptureCannotStopItsReplacement() = runBlocking {
        val capture = Capture()
        capture.lifecycle.start("old")
        capture.lifecycle.video(frame) { true }
        val stopped = assertNotNull(capture.lifecycle.stop())
        val exportEntered = CompletableDeferred<Unit>()
        val finishExport = CompletableDeferred<Unit>()
        val export = async {
            exportEntered.complete(Unit)
            finishExport.await()
            stopped.path
        }
        exportEntered.await()
        capture.lifecycle.start("new")
        capture.lifecycle.video(frame) { true }
        capture.lifecycle.audio(audio) { true }
        finishExport.complete(Unit)
        assertEquals("/recordings/old", export.await())
        assertTrue(capture.lifecycle.isActive)
        assertEquals(1, capture.stopped, "Finishing old export must not stop the current recorder")
        assertEquals(listOf("old", "new"), capture.videoHosts)
        assertEquals(listOf("new"), capture.audioHosts)
        assertEquals("/recordings/new", capture.lifecycle.stop()?.path)
    }

    @Test fun staleInterruptionCannotStopOrChangeTheReplacementRecording() {
        val capture = Capture()
        capture.lifecycle.start("old")
        capture.limit = true
        val interruption = assertNotNull(capture.lifecycle.video(frame) { true })
        capture.lifecycle.stop()
        capture.lifecycle.start("new")
        assertNull(capture.lifecycle.stop(interruption))
        assertTrue(capture.lifecycle.isActive)
        assertEquals(1, capture.stopped)
        capture.lifecycle.video(frame) { true }
        assertEquals(listOf("old", "new"), capture.videoHosts)
        capture.lifecycle.stop()
    }

    @Test fun recordingChecksFrameOwnershipInsideItsLifecycleBoundary() {
        val capture = Capture()
        capture.lifecycle.start("new")
        assertNull(capture.lifecycle.video(frame) { false })
        assertNull(capture.lifecycle.audio(audio) { false })
        assertTrue(capture.videoHosts.isEmpty())
        assertTrue(capture.audioHosts.isEmpty())
        capture.lifecycle.stop()
        assertNull(capture.lifecycle.video(frame) { true })
        assertNull(capture.lifecycle.audio(audio) { true })
        assertFalse(capture.lifecycle.isActive)
    }

    @Test fun acceptedInterruptionStopsExactlyOnce() {
        val capture = Capture()
        capture.lifecycle.start("old")
        capture.limit = true
        val interruption = assertNotNull(capture.lifecycle.audio(audio) { true })
        assertEquals("/recordings/old", capture.lifecycle.stop(interruption)?.path)
        assertNull(capture.lifecycle.stop(interruption))
        assertEquals(1, capture.stopped)
        assertFalse(capture.lifecycle.isActive)
    }

    @Test fun retiredAudioStartCannotRestartLocalPlayback() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val complete = CompletableDeferred<Unit>()
        val engine = object : SessionFeatureTestEngine() {
            override suspend fun startAudio(): Result<Unit> {
                started.complete(Unit)
                complete.await()
                return Result.success(Unit)
            }
        }
        val media = SessionMediaServices()
        try {
            val pending = async { media.setAudioEnabled(true, engine) }
            started.await()
            media.retireLocalMedia()
            complete.complete(Unit)
            assertFalse(pending.await())
            assertFalse(media.audioPlaybackEnabled)
        } finally {
            media.close()
        }
    }
}
