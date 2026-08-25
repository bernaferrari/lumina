package com.luminaflex.ui.viewmodel.session

import com.luminaflex.engine.audio.LocalAudioCapture
import com.luminaflex.engine.audio.RemoteAudioPlayer
import com.luminaflex.engine.protocol.AudioFrame
import com.luminaflex.engine.protocol.PowerAction
import com.luminaflex.engine.protocol.ProtocolEngine
import com.luminaflex.engine.protocol.VideoFrame
import com.luminaflex.ui.platform.SessionRecorder
import com.luminaflex.ui.platform.exportSessionRecording
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.koin.core.annotation.Factory
import org.koin.core.annotation.Named

/**
 * Audio + session recording side effects, extracted from SessionViewModel
 * so the VM only orchestrates Orbit intents/state.
 */
@Factory
class SessionMediaServices(@Named("main") parentScope: CoroutineScope) {
    private val lifecycleJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val parentContext = parentScope.coroutineContext
    private val remoteAudioPlayer = RemoteAudioPlayer()
    private val localAudioCapture = LocalAudioCapture()
    private val sessionRecorder = SessionRecorder()

    private var micConsumerJob: Job? = null

    var audioPlaybackEnabled: Boolean = false
        private set

    var sessionRecordingActive: Boolean = false
        private set

    fun playRemoteAudio(frame: AudioFrame) {
        if (!audioPlaybackEnabled) return
        remoteAudioPlayer.playPcm(frame.samples, frame.sampleRate, frame.channels)
    }

    fun maybeRecordVideoFrame(frame: VideoFrame) {
        if (sessionRecordingActive) sessionRecorder.recordVideoFrame(frame)
    }

    fun maybeRecordAudioFrame(frame: AudioFrame) {
        if (sessionRecordingActive) sessionRecorder.recordAudioFrame(frame)
    }

    suspend fun setAudioEnabled(enabled: Boolean, engine: ProtocolEngine?) {
        audioPlaybackEnabled = enabled
        if (enabled) {
            remoteAudioPlayer.start(48_000, 2)
            engine?.startAudio()
            startMicCapture(engine)
        } else {
            remoteAudioPlayer.stop()
            stopMicCapture()
            engine?.stopAudio()
        }
    }

    suspend fun stopAll(engine: ProtocolEngine?) {
        audioPlaybackEnabled = false
        remoteAudioPlayer.stop()
        stopMicCapture()
        engine?.stopAudio()
        if (sessionRecordingActive) {
            sessionRecordingActive = false
            sessionRecorder.stop()
        }
    }

    fun close() {
        remoteAudioPlayer.stop()
        stopMicCapture()
        lifecycleJob.cancel()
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

    private fun stopMicCapture() {
        localAudioCapture.stop()
        micConsumerJob?.cancel()
        micConsumerJob = null
    }

    private fun startMicCapture(engine: ProtocolEngine?) {
        stopMicCapture()
        // The capture callback fires per PCM buffer on an audio thread; bridge
        // frames into a bounded lossy channel drained by one long-lived
        // Default-dispatcher coroutine instead of launching per frame on Main.
        val pcmChannel = Channel<ByteArray>(capacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        micConsumerJob =
            CoroutineScope(parentContext + lifecycleJob + Dispatchers.Default).launch {
                for (pcm in pcmChannel) {
                    engine?.sendAudioFrame(
                        AudioFrame(
                            samples = pcm,
                            sampleRate = 48_000,
                            channels = 1,
                            timestampUs = 0L,
                        ),
                    )
                }
            }.also { job ->
                job.invokeOnCompletion { pcmChannel.close() }
            }
        localAudioCapture.start(48_000, 1) { pcm ->
            pcmChannel.trySend(pcm)
        }
    }
}
