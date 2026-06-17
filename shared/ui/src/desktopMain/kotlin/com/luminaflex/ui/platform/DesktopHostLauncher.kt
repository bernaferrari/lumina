package com.luminaflex.ui.platform

import com.luminaflex.domain.model.StreamingSettings
import com.luminaflex.hostagent.HostAgentLauncher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

object DesktopHostLauncher {
    private var hostProcess: Process? = null
    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    fun startFromSettings(streaming: StreamingSettings) {
        stop()
        val config = HostAgentLauncher.Config.fromStreaming(streaming)
        val process = HostAgentLauncher.start(config).start()
        hostProcess = process
        _isRunning.value = true
        CoroutineScope(Dispatchers.IO).launch {
            process.inputStream.bufferedReader().forEachLine { line ->
                println("[lumina-host] $line")
            }
            if (hostProcess === process) {
                hostProcess = null
                _isRunning.value = false
            }
        }
    }

    fun stop() {
        hostProcess?.destroy()
        hostProcess = null
        _isRunning.value = false
    }
}