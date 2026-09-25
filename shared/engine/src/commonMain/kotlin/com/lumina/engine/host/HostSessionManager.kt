package com.lumina.engine.host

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
        fps: Int = 30,
        advertise: HostAdvertiseInfo? = null,
        /** Expected E2EE credential (relay device password / access code); null => ECDHE-only.
         * Direct/LAN sessions may omit it (documented fallback), but when set the
         * handshake enforces it. Must be called before [bridge.startHost] binds. */
        e2eeCredential: String? = null,
    ) {
        // A second start while a session is live would double-bind the native
        // host and clobber the recorded state; it is a no-op instead.
        if (_state.value.running) return
        // The credential is read at handshake time from Rust-side state, so it
        // must be installed BEFORE the bind below accepts any viewer.
        bridge.setHostCredential(e2eeCredential)
        bridge.configureFileTransfer()
        bridge.startHost(bindAddr, certPath, fps)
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
                bindAddress = bindAddr,
                certPath = certPath,
                viewerConnected = bridge.hostIsViewerConnected(),
                startedAtEpochMs = Clock.System.now().toEpochMilliseconds(),
            )
    }

    fun stop() {
        if (!_state.value.running) return
        runCatching { PlatformRust.mdnsStopAdvertising() }
            .onFailure { println("WARN [HostSessionManager] mDNS stop failed: ${it.message}") }
        runCatching { bridge.stopHost() }
            .onFailure { println("WARN [HostSessionManager] stopHost failed: ${it.message}") }
        _state.value = HostSessionState()
    }

    fun sendEncodedFrame(width: Int, height: Int, timestampUs: Long, keyframe: Boolean, payload: ByteArray) {
        if (!_state.value.running) return
        bridge.hostSendEncodedPacket(width, height, timestampUs, keyframe, payload)
        _state.update { state ->
            state.copy(
                viewerConnected = bridge.hostIsViewerConnected(),
                framesSent = state.framesSent + 1,
            )
        }
    }

    fun sendHostAudio(samples: ByteArray) {
        if (!_state.value.running || samples.isEmpty()) return
        bridge.hostSendAudio(samples)
    }

    fun refresh() {
        if (!_state.value.running) return
        _state.update { it.copy(viewerConnected = bridge.hostIsViewerConnected()) }
    }

    fun isCurtainEnabled(): Boolean = bridge.hostCurtainEnabled()

    fun streamConfig(): HostStreamRuntimeConfig = bridge.hostStreamConfig()
}

data class HostSessionState(
    val running: Boolean = false,
    val bindAddress: String = "",
    val certPath: String = "",
    val viewerConnected: Boolean = false,
    val framesSent: Long = 0,
    val startedAtEpochMs: Long = 0L,
)
