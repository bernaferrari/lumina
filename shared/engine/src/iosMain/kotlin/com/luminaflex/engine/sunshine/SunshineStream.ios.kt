package com.luminaflex.engine.sunshine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

actual class SunshineStreamController actual constructor() {
    private val mutableState = MutableStateFlow(SunshineStreamState())
    actual val state: StateFlow<SunshineStreamState> = mutableState.asStateFlow()
    actual fun start(request: SunshineStreamRequest) {
        mutableState.value = SunshineStreamState(SunshineStreamPhase.FAILED, error = "Sunshine streaming is currently available on Android")
    }
    actual fun stop() { mutableState.value = SunshineStreamState() }
    actual fun sendInput(event: SunshineInputEvent) { /* Native Sunshine is Android-only. */ }
    actual fun close() { stop() }
}
actual suspend fun sunshineGenerateClientIdentity(deviceName: String): String = error("Sunshine pairing is currently available on Android")
actual suspend fun sunshinePairClient(host: String, pin: String, identityJson: String): String = error("Sunshine pairing is currently available on Android")
actual fun sunshineAvailableCodecs(): Set<String> = emptySet()
