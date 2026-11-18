package com.lumina.engine.host

import android.content.ClipData
import android.content.ClipboardManager
import com.lumina.engine.platform.requirePlatformContext
import com.lumina.engine.rust.NativeCallbackFailures
import com.lumina.engine.rust.guard
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import uniffi.lumina_ffi.HostInputCallback
import uniffi.lumina_ffi.NativeHostInputAdmission

/** Receives already authorized native input or separately scoped clipboard work. */
class AndroidHostInputCallback : HostInputCallback {
    // A failing injector must not throw into the native host input thread.
    override fun onInputJson(json: String, admission: NativeHostInputAdmission) =
        NativeCallbackFailures.guard("HostInputCallback.onInputJson") { deliver(json, admission) }

    private fun deliver(json: String, admission: NativeHostInputAdmission) {
        if (!admission.isCurrent()) return
        val payload = runCatching { Json.parseToJsonElement(json) as? JsonObject }.getOrNull() ?: return
        if ((payload["type"] as? JsonPrimitive)?.content == "clipboard") {
            val text = (payload["text"] as? JsonPrimitive)?.content ?: return
            if (!admission.isCurrent()) return
            requirePlatformContext().getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("Remote clipboard", text))
            return
        }
        val command = parseRemoteInput(payload) ?: return
        val presentedFrameUs = (payload["presented_frame_us"] as? JsonPrimitive)?.longOrNull
        AndroidRemoteInputInjector.inject(command, presentedFrameUs, admission::isCurrent)
    }
}
