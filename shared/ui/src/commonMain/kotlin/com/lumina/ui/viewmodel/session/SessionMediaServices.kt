package com.lumina.ui.viewmodel.session

import com.lumina.engine.audio.RemoteAudioPlayer
import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.PowerAction
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.VideoFrame
import com.lumina.ui.platform.SessionRecorder
import com.lumina.ui.platform.SessionRecorderLock
import com.lumina.ui.platform.exportSessionRecording
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_the_computer_is_disconnected_reconnect_to
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.koin.core.annotation.Factory

/**
 * Audio + session recording side effects, extracted from SessionViewModel
 * so the VM only orchestrates Orbit intents/state.
 */
@Factory
class SessionMediaServices {
    private val remoteAudioPlayer = RemoteAudioPlayer()
    private val sessionRecorder = SessionRecorder()

    private val audioLock = SessionRecorderLock()
    private var audioGeneration = 0L
    private var audioEnabled = false
    val audioPlaybackEnabled: Boolean get() = audioLock.withLock { audioEnabled }

    private val recording = SessionRecordingLifecycle(
        sessionRecorder::start,
        sessionRecorder::recordVideoFrame,
        sessionRecorder::recordAudioFrame,
        sessionRecorder::reachedSizeLimit,
        sessionRecorder::stop,
    )
    val sessionRecordingActive: Boolean get() = recording.isActive

    fun playRemoteAudio(frame: AudioFrame, isCurrent: () -> Boolean = { true }): String? = audioLock.withLock {
        if (!audioEnabled || !isCurrent()) return@withLock null
        remoteAudioPlayer.playPcm(frame.samples, frame.sampleRate, frame.channels)
        val error = remoteAudioPlayer.diagnostics().error ?: return@withLock null
        audioGeneration++
        audioEnabled = false
        remoteAudioPlayer.stop()
        error
    }

    class RecordingInterruption internal constructor(internal val generation: Long, val reason: UiText)
    class CapturedRecording internal constructor(val path: String?)

    fun maybeRecordVideoFrame(
        frame: VideoFrame,
        isCurrent: () -> Boolean = {
            true
        },
    ): RecordingInterruption? = recording.video(frame, isCurrent)
    fun maybeRecordAudioFrame(frame: AudioFrame, isCurrent: () -> Boolean = { true }): RecordingInterruption? =
        recording.audio(frame, isCurrent)

    /** An old queued interruption cannot stop a replacement recording. */
    fun captureRecordingStop(expected: RecordingInterruption? = null): CapturedRecording? = recording.stop(expected)

    /** Remote speaker playback never enables the viewer's microphone. */
    suspend fun setAudioEnabled(enabled: Boolean, engine: ProtocolEngine?, isCurrent: () -> Boolean = { true }): Boolean {
        val activeEngine = checkNotNull(engine) { uiText(Res.string.msg_the_computer_is_disconnected_reconnect_to) }
        val generation = audioLock.withLock {
            if (!isCurrent()) return@withLock null
            ++audioGeneration
            if (!enabled) {
                audioEnabled = false
                remoteAudioPlayer.stop()
            }
            audioGeneration
        } ?: return false
        if (!enabled) {
            activeEngine.stopAudio().getOrThrow()
            return audioLock.withLock { generation == audioGeneration && isCurrent() }
        }
        activeEngine.startAudio().getOrThrow()
        try {
            val admitted = audioLock.withLock {
                if (generation != audioGeneration || !isCurrent()) return@withLock false
                remoteAudioPlayer.start(48_000, 2)
                audioEnabled = true
                true
            }
            if (!admitted && audioLock.withLock { generation == audioGeneration && isCurrent() }) activeEngine.stopAudio()
            return admitted
        } catch (error: Exception) {
            audioLock.withLock {
                if (generation == audioGeneration) {
                    audioEnabled = false
                    remoteAudioPlayer.stop()
                }
            }
            if (audioLock.withLock { generation == audioGeneration && isCurrent() }) activeEngine.stopAudio()
            throw error
        }
    }

    /** Retire local resources synchronously before a replacement session can start. */
    fun retireLocalMedia(): CapturedRecording? {
        audioLock.withLock {
            audioGeneration++
            audioEnabled = false
            remoteAudioPlayer.stop()
        }
        return recording.stop()
    }

    fun close() {
        retireLocalMedia()
    }

    fun startRecording(hostId: String) = recording.start(hostId)

    suspend fun stopRecording(): RecordingStopResult = captureRecordingStop()?.let { exportRecording(it) }
        ?: RecordingStopResult(null, null)

    /** This operation cannot touch the currently active recording or audio session. */
    suspend fun exportRecording(capture: CapturedRecording): RecordingStopResult {
        val exported = capture.path?.let {
            try {
                withContext(Dispatchers.Default) { exportSessionRecording(it) }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
        return RecordingStopResult(path = capture.path, exportedPath = exported)
    }

    data class RecordingStopResult(val path: String?, val exportedPath: String?)

    fun recordingToastMessage(partialRecording: Boolean, starting: Boolean, stop: RecordingStopResult? = null): UiText =
        SessionLifecyclePolicy.recordingToastMessage(
            partialRecording = partialRecording,
            starting = starting,
            path = stop?.path,
            exportedPath = stop?.exportedPath,
        )

    suspend fun sendPowerAction(engine: ProtocolEngine?, action: PowerAction): Result<Unit>? = engine?.sendPowerAction(action)

    suspend fun sendCollabCursor(engine: ProtocolEngine?, x: Float, y: Float, active: Boolean) {
        engine?.sendCollaboratorCursor(
            participantId = "local",
            name = "You",
            x = x,
            y = y,
            active = active,
        )
    }
}
