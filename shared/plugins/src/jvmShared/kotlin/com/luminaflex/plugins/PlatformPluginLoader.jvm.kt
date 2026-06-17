package com.luminaflex.plugins

internal actual fun createDynamicLoader(): PluginLoader = JvmDynamicPluginLoader()