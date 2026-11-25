package com.lumina.engine.host

import com.lumina.domain.logging.LuminaLog
import com.lumina.domain.model.VideoCodec
import com.lumina.engine.file.configureFileTransfer
import com.lumina.engine.platform.PlatformRust
import com.lumina.engine.rust.RustEngineBridge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.koin.core.annotation.Singleton
import kotlin.time.Clock

@Singleton
class HostSessionManager(private val bridge: RustEngineBridge) {
    private val _state = MutableStateFlow(HostSessionState())
    val state: StateFlow<HostSessionState> = _state.asStateFlow()

    fun start(
        bindAddr: String,
        certPath: String,
        codec: VideoCodec,
        streamConfig: HostStreamRuntimeConfig,
        advertise: HostAdvertiseInfo? = null,
        audioSharing: HostAudioSharing = HostAudioSharing.Off,
    ) {
        // A second start while a session is live would double-bind the native
        // host and clobber the recorded state; it is a no-op instead.
        if (_state.value.running) return
        bridge.configureFileTransfer()
        bridge.startHost(bindAddr, certPath, streamConfig.maxFps)
        try {
            bridge.configureHostVideo(
                if (codec == VideoCodec.H265) "HEVC" else codec.name,
                streamConfig.maxWidth,
                streamConfig.maxHeight,
                streamConfig.bitrateKbps,
                streamConfig.maxFps,
            )
        } catch (failure: Exception) {
            runCatching { bridge.stopHost() }
            throw failure
        }
        advertise?.let { info ->
            runCatching {
                PlatformRust.mdnsAdvertise(
                    hostId = info.hostId,
                    name = info.name,
                    port = info.port,
                    platform = info.platform,
                )
            }
        }
        _state.value =
            HostSessionState(
                running = true,
                audioSharing = audioSharing,
                bindAddress = bindAddr,
                certPath = certPath,
                viewerConnected = bridge.hostIsViewerConnected(),
                startedAtEpochMs = Clock.System.now().toEpochMilliseconds(),
            )
    }

    fun stop() {
        if (!_state.value.running) return
        runCatching { PlatformRust.mdnsStopAdvertising() }
            .onFailure { LuminaLog.warn("HostSessionManager", "mDNS stop failed", it) }
        runCatching { bridge.stopHost() }
            .onFailure { LuminaLog.warn("HostSessionManager", "stopHost failed", it) }
        _state.value = HostSessionState()
    }

    fun sendEncodedFrame(width: Int, height: Int, timestampUs: Long, keyframe: Boolean, payload: ByteArray) {
        if (!_state.value.running) return
        val connected = bridge.hostIsViewerConnected()
        _state.update { it.copy(viewerConnected = connected) }
        if (!connected) return
        bridge.hostSendEncodedPacket(width, height, timestampUs, keyframe, payload)
        _state.update { state ->
            state.copy(
                viewerConnected = bridge.hostIsViewerConnected(),
                framesSent = state.framesSent + 1,
            )
        }
    }

    fun updateAudioSharing(audioSharing: HostAudioSharing) {
        _state.update { if (it.running) it.copy(audioSharing = audioSharing) else it }
    }

    fun sendHostAudio(samples: ByteArray) {
        if (_state.value.audioSharing != HostAudioSharing.Active || samples.isEmpty()) return
        if (!bridge.hostIsViewerConnected()) return
        bridge.hostSendAudio(samples)
    }

    fun refresh() {
        if (!_state.value.running) return
        _state.update { it.copy(viewerConnected = bridge.hostIsViewerConnected()) }
    }

    fun streamConfig(): HostStreamRuntimeConfig = bridge.hostStreamConfig()

    fun takeKeyframeRequest(): Boolean = bridge.hostTakeKeyframeRequest()
}

enum class HostAudioSharing { Off, Starting, Active, Unavailable }

data class HostSessionState(
    val running: Boolean = false,
    val bindAddress: String = "",
    val certPath: String = "",
    val viewerConnected: Boolean = false,
    val framesSent: Long = 0,
    val startedAtEpochMs: Long = 0L,
    val audioSharing: HostAudioSharing = HostAudioSharing.Off,
)
