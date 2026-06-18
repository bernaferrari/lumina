package com.luminaflex.engine.host

import uniffi.lumina_ffi.HostInputCallback

class AndroidHostInputCallback : HostInputCallback {
    override fun onInputJson(json: String) {
        AndroidRemoteInputInjector.inject(json)
    }
}