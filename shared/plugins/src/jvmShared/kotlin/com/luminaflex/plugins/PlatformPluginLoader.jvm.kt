package com.luminaflex.plugins

internal actual fun createDynamicLoader(signatureVerifier: PluginSignatureVerifier): PluginLoader =
    JvmDynamicPluginLoader(signatureVerifier)
