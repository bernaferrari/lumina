package com.lumina.plugins

import org.koin.core.annotation.Singleton

@Singleton(binds = [PluginLoader::class])
class CompositePluginLoader(signatureVerifier: PluginSignatureVerifier) : PluginLoader by createDynamicLoader(signatureVerifier)

internal expect fun createDynamicLoader(signatureVerifier: PluginSignatureVerifier): PluginLoader
