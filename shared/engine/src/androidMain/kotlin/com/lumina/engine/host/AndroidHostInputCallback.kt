package com.lumina.engine.host

import android.content.ClipData
import android.content.ClipboardManager
import com.lumina.engine.platform.requirePlatformContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import uniffi.lumina_ffi.HostInputCallback
import uniffi.lumina_ffi.NativeHostInputAdmission

/** Receives already authorized native input or separately scoped clipboard work. */
class AndroidHostInputCallback : HostInputCallback {
    override fun onInputJson(json: String, admission: NativeHostInputAdmission) {
        if (!admission.isCurrent()) return
        val payload = runCatching { Json.parseToJsonElement(json) as? JsonObject }.getOrNull() ?: return
        if (payload["type"]?.jsonPrimitive?.content == "clipboard") {
            val text = payload["text"]?.jsonPrimitive?.content ?: return
            if (!admission.isCurrent()) return
            requirePlatformContext().getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("Remote clipboard", text))
            return
        }
        if (admission.isCurrent()) AndroidRemoteInputInjector.inject(json)
    }
}
