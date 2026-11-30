@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.lumina.ui.platform

import com.lumina.connectivity.discovery.HostMdnsAdvertiser
import com.lumina.domain.model.StreamQualityProfiles
import com.lumina.domain.model.StreamingSettings
import com.lumina.engine.platform.resolveHostCertPath
import com.lumina.ui.res.Res
import com.lumina.ui.res.platform_couldn_t_start_screen_sharing
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import lumina_ffi.*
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
    private val _lastError = MutableStateFlow<UiText?>(null)
    val lastError: StateFlow<UiText?> = _lastError.asStateFlow()

    // One owned scope; each mDNS start/stop chains on the previous one so a quick
    // start-then-stop can never land out of order and leave the host advertised.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var mdnsJob: Job? = null

    private fun enqueueMdns(action: suspend () -> Unit) {
        val previous = mdnsJob
        mdnsJob = scope.launch {
            previous?.join()
            action()
        }
    }

    fun startFromSettings(streaming: StreamingSettings) {
        val profile = StreamQualityProfiles.resolve(streaming)
        val certPath = resolveHostCertPath("host-cert.der")
        _lastError.value = null
        var failureMessage: UiText? = null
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
                // The OS's own localized reason, when it gives one.
                failureMessage = error.value?.localizedDescription?.let(::verbatim)
                    ?: uiText(Res.string.platform_couldn_t_start_screen_sharing)
            }
            ok
        }
        _isRunning.value = started || bridge.iosHostIsRunning()
        if (!_isRunning.value) {
            _lastError.value = failureMessage ?: uiText(Res.string.platform_couldn_t_start_screen_sharing)
            return
        }
        enqueueMdns { mdnsAdvertiser.start() }
    }

    fun stop() {
        bridge.stopIosHost()
        _isRunning.value = false
        _lastError.value = null
        enqueueMdns { mdnsAdvertiser.stop() }
    }

    fun refresh() {
        _isRunning.value = bridge.iosHostIsRunning()
    }
}
