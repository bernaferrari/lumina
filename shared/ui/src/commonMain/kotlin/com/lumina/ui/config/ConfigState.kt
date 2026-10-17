package com.lumina.ui.config

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.repository.ConfigRepository

/**
 * The app config as Compose state. The flow is remembered per repository:
 * `observeConfig()` may build a new flow on every call, and handing
 * `collectAsState` a different flow on each recomposition restarts its
 * collector (and re-emits the initial value) every time.
 */
@Composable
fun ConfigRepository.collectConfigAsState(): State<LuminaConfig> {
    val config = remember(this) { observeConfig() }
    val initial = remember { LuminaConfig() }
    return config.collectAsState(initial)
}
