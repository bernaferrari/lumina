@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.lumina.engine.sunshine

import com.lumina.engine.rust.IosFfiInterop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import lumina_ffi.LuminaGpuVideoView
import lumina_ffi.LuminaSunshineStream
import platform.Foundation.NSDictionary
import platform.Foundation.NSLock

actual class SunshineStreamController actual constructor() {
    internal val captureState = IosSunshineCaptureState()
    private val session = SunshineSession(IosSunshineBackend(captureState))
    actual val state = session.state
    actual fun start(request: SunshineStreamRequest) = session.start(request)
    actual fun stop() = session.stop()
    actual fun sendInput(event: SunshineInputEvent): InputAdmission = session.sendInput(event)
    actual fun sendInputs(events: List<SunshineInputEvent>): InputAdmission = session.sendInputs(events)
    actual suspend fun sendInputsAwaitingDelivery(events: List<SunshineInputEvent>, onlySessionGeneration: Long): SunshineInputDelivery =
        session.sendInputsAwaitingDelivery(events, onlySessionGeneration)
    actual fun close() {
        captureState.clear()
        session.close()
    }
    fun attachSurface(view: LuminaGpuVideoView) = session.attachSurface(view)
    fun detachSurface(view: LuminaGpuVideoView) = session.detachSurface(view)
}

internal class IosSunshineCaptureState {
    private val lock = NSLock()
    private var native: LuminaSunshineStream? = null

    fun set(stream: LuminaSunshineStream) {
        lock.lock()
        native = stream
        lock.unlock()
    }

    fun clear(stream: LuminaSunshineStream? = null) {
        lock.lock()
        if (stream == null || native === stream) native = null
        lock.unlock()
    }

    fun current(): LuminaSunshineStream? {
        lock.lock()
        val result = native
        lock.unlock()
        return result
    }
}

private class IosSunshineBackend(private val captureState: IosSunshineCaptureState) : SunshineSessionBackend<LuminaGpuVideoView> {
    override suspend fun open(request: SunshineStreamRequest, surface: LuminaGpuVideoView): SunshineSessionConnection {
        val native = LuminaSunshineStream(surface)
        try {
            IosFfiInterop.runBool("Open Sunshine") {
                native.openHost(
                    request.host,
                    request.identityJson,
                    request.codec,
                    request.width.toUInt(),
                    request.height.toUInt(),
                    request.fps.toUInt(),
                    request.bitrateKbps.toUInt(),
                    it,
                )
            }
            captureState.set(native)
            return object : SunshineSessionConnection {
                override fun audioHealth(): SunshineAudioHealth {
                    val info = native.audioHealth() as NSDictionary
                    fun count(key: String) = (info.objectForKey(key) as? Number)?.toLong() ?: 0L
                    return SunshineAudioHealth(
                        available = true,
                        transportDrops = count("transportDrops"),
                        opusPackets = count("opusPackets"),
                        fecPackets = count("fecPackets"),
                        recoveredPackets = count("recoveredPackets"),
                        malformedPackets = count("malformedPackets"),
                        playbackDrops = count("droppedBuffers"),
                        sinkFailures = count("sinkFailures"),
                        error = info.objectForKey("error") as? String,
                    )
                }
                override suspend fun poll(): SunshineDecodedFrame? {
                    val presented = IosFfiInterop.runResult("Present Sunshine") { native.pollAndPresentAndReturnError(it) }
                    return if (presented.boolValue) SunshineDecodedFrame(request.width, request.height, presented.longLongValue) else null
                }
                override suspend fun sendInput(event: SunshineInputEvent) {
                    IosFfiInterop.runBool("Send Sunshine input") { error ->
                        when (event) {
                            is SunshineInputEvent.MoveAbsolute -> native.sendMouseMoveAbsoluteWithX(event.x, event.y, error)
                            is SunshineInputEvent.MoveRelative -> native.sendMouseMoveRelativeWithDx(event.dx, event.dy, error)
                            is SunshineInputEvent.Button -> native.sendMouseButtonWithButton(event.button.toUByte(), event.pressed, error)
                            is SunshineInputEvent.Scroll -> native.sendScrollWithDx(event.dx, event.dy, error)
                            is SunshineInputEvent.Key -> native.sendKeyWithKeyCode(event.keyCode.toUInt(), event.pressed, error)
                            is SunshineInputEvent.Text -> native.sendText(event.text, error)
                        }
                    }
                }
                override suspend fun close() {
                    try {
                        native.stop()
                    } finally {
                        captureState.clear(native)
                    }
                }
            }
        } catch (error: Exception) {
            native.stop()
            captureState.clear(native)
            throw error
        }
    }
}

actual suspend fun sunshineGenerateClientIdentity(deviceName: String): String = withContext(Dispatchers.IO) {
    IosFfiInterop.runResult("Generate Sunshine identity") { LuminaSunshineStream.generateIdentityWithDeviceName(deviceName, it) }
}
actual suspend fun sunshinePairClient(host: String, pin: String, identityJson: String): String = withContext(Dispatchers.IO) {
    IosFfiInterop.runResult("Pair Sunshine") { LuminaSunshineStream.pairWithHost(host, pin, identityJson, it) }
}
actual fun sunshineAvailableCodecs(): Set<String> = LuminaSunshineStream.availableCodecs().filterIsInstance<String>().toSet()

actual fun sunshinePlaybackCapabilities(): Set<SunshinePlaybackCapability> = setOf(
    SunshinePlaybackCapability.VIDEO,
    SunshinePlaybackCapability.AUDIO,
)
