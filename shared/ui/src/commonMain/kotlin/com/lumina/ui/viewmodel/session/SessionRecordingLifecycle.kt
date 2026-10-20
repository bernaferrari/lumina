package com.lumina.ui.viewmodel.session

import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.VideoFrame
import com.lumina.ui.platform.SessionRecorderLock
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_a_recording_is_already_running
import com.lumina.ui.res.msg_recording_reached_its_size_limit
import com.lumina.ui.res.msg_recording_stopped_because_it_couldn_t
import com.lumina.ui.text.uiText
import kotlinx.coroutines.CancellationException

/** Atomically retires one capture. Export receives only its immutable result, never the current recorder. */
internal class SessionRecordingLifecycle(
    private val startCapture: (String) -> Unit,
    private val writeVideo: (VideoFrame) -> Unit,
    private val writeAudio: (AudioFrame) -> Unit,
    private val sizeLimitReached: () -> Boolean,
    private val stopCapture: () -> String?,
) {
    private val lock = SessionRecorderLock()
    private var generation = 0L
    private var active = false
    val isActive: Boolean get() = lock.withLock { active }

    fun start(hostId: String) = lock.withLock {
        check(!active) { uiText(Res.string.msg_a_recording_is_already_running) }
        startCapture(hostId.ifBlank { "session" })
        generation++
        active = true
    }

    fun video(frame: VideoFrame, isCurrent: () -> Boolean): SessionMediaServices.RecordingInterruption? = record(isCurrent) {
        writeVideo(frame)
    }
    fun audio(frame: AudioFrame, isCurrent: () -> Boolean): SessionMediaServices.RecordingInterruption? =
        record(isCurrent) { writeAudio(frame) }

    fun stop(expected: SessionMediaServices.RecordingInterruption? = null): SessionMediaServices.CapturedRecording? = lock.withLock {
        if (!active || expected != null && generation != expected.generation) return@withLock null
        active = false
        generation++
        SessionMediaServices.CapturedRecording(stopCapture())
    }

    private fun record(isCurrent: () -> Boolean, write: () -> Unit): SessionMediaServices.RecordingInterruption? = lock.withLock {
        if (!active || !isCurrent()) return@withLock null
        try {
            write()
            if (sizeLimitReached()) {
                SessionMediaServices.RecordingInterruption(
                    generation,
                    uiText(Res.string.msg_recording_reached_its_size_limit),
                )
            } else {
                null
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            SessionMediaServices.RecordingInterruption(generation, uiText(Res.string.msg_recording_stopped_because_it_couldn_t))
        }
    }
}
