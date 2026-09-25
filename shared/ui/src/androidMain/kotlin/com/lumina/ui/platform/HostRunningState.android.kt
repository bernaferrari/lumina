package com.lumina.ui.platform

import com.lumina.engine.host.HostSessionManager
import org.koin.java.KoinJavaComponent.getKoin

actual fun isLocalHostRunning(): Boolean = getKoin()
    .get<HostSessionManager>()
    .state.value.running
