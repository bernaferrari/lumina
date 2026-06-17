package com.luminaflex.ui.platform

import com.luminaflex.connectivity.discovery.HostMdnsAdvertiser
import com.luminaflex.domain.model.StreamingSettings
import com.luminaflex.domain.model.StreamQualityProfiles
import com.luminaflex.engine.platform.resolveHostCertPath
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import lumina_ffi.LuminaFfiBridge
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

@OptIn(ExperimentalForeignApi::class)
object IosHostLauncher : KoinComponent {
    private val mdnsAdvertiser: HostMdnsAdvertiser by inject()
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
        if (_isRunning.value) {
            CoroutineScope(Dispatchers.Default).launch {
                mdnsAdvertiser.start()
            }
        }
    }

    fun stop() {
        bridge.stopIosHost()
        _isRunning.value = false
        CoroutineScope(Dispatchers.Default).launch {
            mdnsAdvertiser.stop()
        }
    }

    fun refresh() {
        _isRunning.value = bridge.iosHostIsRunning()
    }
}