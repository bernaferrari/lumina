package com.lumina.plugins

internal actual fun createDynamicLoader(signatureVerifier: PluginSignatureVerifier): PluginLoader =
    JvmDynamicPluginLoader(signatureVerifier)
