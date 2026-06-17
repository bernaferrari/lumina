package com.luminaflex.ui.platform

import com.luminaflex.domain.model.StreamingSettings
import com.luminaflex.domain.model.StreamQualityProfiles
import com.luminaflex.engine.platform.resolveHostCertPath
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import lumina_ffi.LuminaFfiBridge

@OptIn(ExperimentalForeignApi::class)
object IosHostLauncher {
    private val bridge = LuminaFfiBridge.shared()
    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    fun startFromSettings(streaming: StreamingSettings) {
        val profile = StreamQualityProfiles.resolve(streaming)
        val certPath = resolveHostCertPath("host-cert.der")
        val started = bridge.startIosHostWithBindAddr(
            bindAddr = "0.0.0.0:4433",
            certPath = certPath,
            fps = profile.targetFps.toUInt(),
            maxWidth = profile.resolution.width.toUInt(),
            maxHeight = profile.resolution.height.toUInt(),
            bitrateKbps = profile.targetBitrateKbps.toUInt(),
            error = null,
        )
        _isRunning.value = started || bridge.iosHostIsRunning()
    }

    fun stop() {
        bridge.stopIosHost()
        _isRunning.value = false
    }

    fun refresh() {
        _isRunning.value = bridge.iosHostIsRunning()
    }
}