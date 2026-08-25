@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.luminaflex.ui.platform

import com.luminaflex.connectivity.discovery.HostMdnsAdvertiser
import com.luminaflex.domain.model.StreamQualityProfiles
import com.luminaflex.domain.model.StreamingSettings
import com.luminaflex.engine.platform.resolveHostCertPath
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import lumina_ffi.LuminaFfiBridge
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import platform.Foundation.NSError

@OptIn(ExperimentalForeignApi::class)
object IosHostLauncher : KoinComponent {
    private val mdnsAdvertiser: HostMdnsAdvertiser by inject()
    private val bridge = LuminaFfiBridge.shared()
    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()
    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    fun startFromSettings(streaming: StreamingSettings, e2eeCredential: String? = null) {
        val profile = StreamQualityProfiles.resolve(streaming)
        val certPath = resolveHostCertPath("host-cert.der")
        _lastError.value = null
        var failureMessage: String? = null
        // Install the expected E2EE credential before the bind so viewers are
        // authenticated from the first handshake (null => ECDHE-only, which is
        // acceptable for attended direct/LAN hosting).
        bridge.setHostCredential(e2eeCredential)
        val started = memScoped {
            val error = alloc<ObjCObjectVar<NSError?>>()
            error.value = null
            val ok = bridge.startIosHostWithBindAddr(
                bindAddr = "0.0.0.0:4433",
                certPath = certPath,
                fps = profile.targetFps.toUInt(),
                maxWidth = profile.resolution.width.toUInt(),
                maxHeight = profile.resolution.height.toUInt(),
                bitrateKbps = profile.targetBitrateKbps.toUInt(),
                error = error.ptr,
            )
            if (!ok) {
                failureMessage = error.value?.localizedDescription ?: "Couldn't start screen sharing"
            }
            ok
        }
        _isRunning.value = started || bridge.iosHostIsRunning()
        if (!_isRunning.value) {
            _lastError.value = failureMessage ?: "Couldn't start screen sharing"
            return
        }
        CoroutineScope(Dispatchers.Default).launch {
            mdnsAdvertiser.start()
        }
    }

    fun stop() {
        bridge.stopIosHost()
        _isRunning.value = false
        _lastError.value = null
        CoroutineScope(Dispatchers.Default).launch {
            mdnsAdvertiser.stop()
        }
    }

    fun refresh() {
        _isRunning.value = bridge.iosHostIsRunning()
    }
}
