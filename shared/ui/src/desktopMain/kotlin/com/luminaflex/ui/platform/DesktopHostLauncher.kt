package com.luminaflex.ui.platform

import com.luminaflex.connectivity.discovery.HostMdnsAdvertiser
import com.luminaflex.domain.model.StreamingSettings
import com.luminaflex.domain.repository.ConfigRepository
import com.luminaflex.engine.platform.resolveHostCertPath
import com.luminaflex.hostagent.HostAgentLauncher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

object DesktopHostLauncher : KoinComponent {
    private val mdnsAdvertiser: HostMdnsAdvertiser by inject()
    private val configRepository: ConfigRepository by inject()
    private var hostProcess: Process? = null
    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    fun startFromSettings(streaming: StreamingSettings) {
        stop()
        val appConfig = runBlocking { configRepository.getConfig() }
        val config = HostAgentLauncher.Config.fromStreaming(streaming).copy(
            relayUrl = appConfig.connectivity.relayUrl,
            relayDeviceId = appConfig.connectivity.relayDeviceId,
            relayDeviceToken = appConfig.connectivity.relayDeviceToken,
            onDisconnect = appConfig.security.onDisconnectAction,
            certOut = resolveHostCertPath("host-cert.der"),
            audio = appConfig.features.sessionAudio,
            idleTimeoutMinutes = appConfig.security.idleTimeoutMinutes,
            maxSessionMinutes = appConfig.security.maxSessionMinutes,
            allowCidrs = appConfig.security.allowCidrList,
            // Host power actions stay off by default; operators opt in via CLI /
            // HostAgentLauncher.Config.allowPowerActions when packaging.
        )
        val process = try {
            HostAgentLauncher.start(config).start()
        } catch (error: Exception) {
            _isRunning.value = false
            throw error
        }
        hostProcess = process
        _isRunning.value = true
        CoroutineScope(Dispatchers.IO).launch {
            mdnsAdvertiser.start()
        }
        CoroutineScope(Dispatchers.IO).launch {
            val verbose = runBlocking { configRepository.getConfig().features.developerMode }
            process.inputStream.bufferedReader().forEachLine { line ->
                if (verbose) {
                    println("[lumina-host] $line")
                }
            }
            val code = process.waitFor()
            if (hostProcess === process) {
                hostProcess = null
                _isRunning.value = false
            }
            if (code != 0 && verbose) {
                println("[lumina-host] exited with code $code")
            }
        }
    }

    fun stop() {
        hostProcess?.destroy()
        hostProcess = null
        _isRunning.value = false
        CoroutineScope(Dispatchers.IO).launch {
            mdnsAdvertiser.stop()
        }
    }
}
