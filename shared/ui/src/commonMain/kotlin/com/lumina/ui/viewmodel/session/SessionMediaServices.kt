package com.lumina.ui.viewmodel.session

import com.lumina.engine.audio.RemoteAudioPlayer
import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.PowerAction
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.VideoFrame
import com.lumina.ui.platform.SessionRecorder
import com.lumina.ui.platform.exportSessionRecording
import org.koin.core.annotation.Factory

/**
 * Audio + session recording side effects, extracted from SessionViewModel
 * so the VM only orchestrates Orbit intents/state.
 */
@Factory
class SessionMediaServices {
    private val remoteAudioPlayer = RemoteAudioPlayer()
    private val sessionRecorder = SessionRecorder()

    var audioPlaybackEnabled: Boolean = false
        private set

    var sessionRecordingActive: Boolean = false
        private set

    fun playRemoteAudio(frame: AudioFrame): String? {
        if (!audioPlaybackEnabled) return null
        remoteAudioPlayer.playPcm(frame.samples, frame.sampleRate, frame.channels)
        val error = remoteAudioPlayer.diagnostics().error ?: return null
        audioPlaybackEnabled = false
        remoteAudioPlayer.stop()
        return error
    }

    fun maybeRecordVideoFrame(frame: VideoFrame) {
        if (sessionRecordingActive) sessionRecorder.recordVideoFrame(frame)
    }

    fun maybeRecordAudioFrame(frame: AudioFrame) {
        if (sessionRecordingActive) sessionRecorder.recordAudioFrame(frame)
    }

    /** Remote speaker playback never enables the viewer's microphone. */
    suspend fun setAudioEnabled(enabled: Boolean, engine: ProtocolEngine?) {
        val activeEngine = checkNotNull(engine) { "The computer is disconnected. Reconnect to play audio." }
        if (enabled) {
            activeEngine.startAudio().getOrThrow()
            try {
                remoteAudioPlayer.start(48_000, 2)
                audioPlaybackEnabled = true
            } catch (error: Exception) {
                audioPlaybackEnabled = false
                remoteAudioPlayer.stop()
                activeEngine.stopAudio()
                throw error
            }
        } else {
            // Stop local sound immediately, even if the connection has failed.
            audioPlaybackEnabled = false
            remoteAudioPlayer.stop()
            activeEngine.stopAudio().getOrThrow()
        }
    }

    suspend fun stopAll(engine: ProtocolEngine?) {
        audioPlaybackEnabled = false
        remoteAudioPlayer.stop()
        engine?.stopAudio()
        if (sessionRecordingActive) {
            sessionRecordingActive = false
            sessionRecorder.stop()
        }
    }

    fun close() {
        audioPlaybackEnabled = false
        remoteAudioPlayer.stop()
    }

    fun startRecording(hostId: String) {
        sessionRecordingActive = true
        sessionRecorder.start(hostId.ifBlank { "session" })
    }

    fun stopRecording(): RecordingStopResult {
        sessionRecordingActive = false
        val path = sessionRecorder.stop()
        val exported = path?.let { exportSessionRecording(it) }
        return RecordingStopResult(path = path, exportedPath = exported)
    }

    data class RecordingStopResult(val path: String?, val exportedPath: String?)

    fun recordingToastMessage(partialRecording: Boolean, starting: Boolean, stop: RecordingStopResult? = null): String =
        SessionLifecyclePolicy.recordingToastMessage(
            partialRecording = partialRecording,
            starting = starting,
            path = stop?.path,
            exportedPath = stop?.exportedPath,
        )

    suspend fun sendCurtain(engine: ProtocolEngine?, enabled: Boolean): Result<Unit>? = engine?.sendCurtain(enabled)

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
