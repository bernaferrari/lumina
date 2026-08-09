package com.luminaflex.engine.host

import uniffi.lumina_ffi.HostInputCallback

class AndroidHostInputCallback : HostInputCallback {
    override fun onInputJson(json: String) {
        if (json.contains("\"type\":\"clipboard\"") || json.contains("\"type\": \"clipboard\"")) {
            return
        }
        AndroidRemoteInputInjector.inject(json)
    }
}
