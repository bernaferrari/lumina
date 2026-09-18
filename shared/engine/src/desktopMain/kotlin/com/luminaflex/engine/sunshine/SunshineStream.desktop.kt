package com.luminaflex.engine.sunshine

import com.luminaflex.engine.rust.NativeLibraryLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

actual class SunshineStreamController actual constructor() {
    private val mutableState = MutableStateFlow(SunshineStreamState())
    actual val state: StateFlow<SunshineStreamState> = mutableState.asStateFlow()
    actual fun start(request: SunshineStreamRequest) {
        val diagnostic = SunshineSessionDiagnostic(SunshineSessionDiagnosticCode.UNSUPPORTED_CAPABILITY)
        mutableState.value = SunshineStreamState(
            phase = SunshineStreamPhase.FAILED,
            error = diagnostic.userMessage,
            diagnostic = diagnostic,
            recoveryState = diagnostic.recoveryState,
        )
    }
    actual fun stop() { mutableState.value = SunshineStreamState() }
    actual fun sendInput(event: SunshineInputEvent) {
        throw SunshineUnsupportedCapabilityException(
            capability = SunshinePlaybackCapability.VIDEO,
            platform = "desktop",
            operation = "Sunshine surface input",
        )
    }
    actual fun close() { stop() }
}

actual suspend fun sunshineGenerateClientIdentity(deviceName: String): String = withContext(Dispatchers.IO) {
    NativeLibraryLoader.ensureLoaded()
    uniffi.lumina_ffi.sunshineGenerateIdentity(deviceName)
}

actual suspend fun sunshinePairClient(host: String, pin: String, identityJson: String): String = withContext(Dispatchers.IO) {
    NativeLibraryLoader.ensureLoaded()
    uniffi.lumina_ffi.sunshinePair(host, pin, identityJson)
}

actual fun sunshineAvailableCodecs(): Set<String> = emptySet()
actual fun sunshinePlaybackCapabilities(): Set<SunshinePlaybackCapability> = emptySet()
