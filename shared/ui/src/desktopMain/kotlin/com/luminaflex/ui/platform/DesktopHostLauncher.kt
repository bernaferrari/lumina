package com.luminaflex.ui.platform

import com.luminaflex.connectivity.discovery.HostMdnsAdvertiser
import com.luminaflex.domain.model.StreamingSettings
import com.luminaflex.domain.repository.ConfigRepository
import com.luminaflex.engine.platform.resolveHostCertPath
import com.luminaflex.hostagent.HostAgentLauncher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

object DesktopHostLauncher : KoinComponent {
    private val mdnsAdvertiser: HostMdnsAdvertiser by inject()
    private val configRepository: ConfigRepository by inject()

    // One owned scope for all background work (mDNS, process drain); cancelled
    // in stop() so no coroutine outlives a stopped host.
    private val launcherScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var drainJob: Job? = null

    // Guarded by `this`: written from the drain coroutine (IO) and from Main.
    private var hostProcess: Process? = null

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    suspend fun startFromSettings(streaming: StreamingSettings) {
        stop()
        // Main-safe: config read and process spawn stay off the caller's thread.
        val appConfig = withContext(Dispatchers.IO) { configRepository.getConfig() }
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
        val process =
            withContext(Dispatchers.IO) {
                try {
                    HostAgentLauncher.start(config).start()
                } catch (error: Exception) {
                    _isRunning.value = false
                    throw error
                }
            }
        synchronized(this) { hostProcess = process }
        _isRunning.value = true
        launcherScope.launch { mdnsAdvertiser.start() }
        drainJob =
            launcherScope.launch {
                val verbose = configRepository.getConfig().features.developerMode
                process.inputStream.bufferedReader().forEachLine { line ->
                    if (verbose) {
                        println("[lumina-host] $line")
                    }
                }
                val code = process.waitFor()
                synchronized(this@DesktopHostLauncher) {
                    if (hostProcess === process) {
                        hostProcess = null
                        _isRunning.value = false
                        drainJob = null
                    }
                }
                if (code != 0 && verbose) {
                    println("[lumina-host] exited with code $code")
                }
            }
    }

    fun stop() {
        synchronized(this) {
            hostProcess?.destroy()
            hostProcess = null
        }
        drainJob?.cancel()
        drainJob = null
        _isRunning.value = false
        launcherScope.launch { mdnsAdvertiser.stop() }
    }

    /** Release all resources; for application shutdown only. */
    fun shutdown() {
        stop()
        launcherScope.cancel()
    }
}
