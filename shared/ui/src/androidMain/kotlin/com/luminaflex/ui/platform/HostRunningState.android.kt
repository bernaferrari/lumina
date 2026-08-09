package com.luminaflex.ui.platform

import com.luminaflex.engine.host.HostSessionManager
import org.koin.java.KoinJavaComponent.getKoin

actual fun isLocalHostRunning(): Boolean = getKoin()
    .get<HostSessionManager>()
    .state.value.running
