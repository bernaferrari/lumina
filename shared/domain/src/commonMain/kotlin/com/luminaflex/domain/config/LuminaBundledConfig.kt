package com.luminaflex.domain.config

internal expect fun readBundledDefaultYaml(): String?

object LuminaBundledConfig {
    fun loadDefaultYaml(): String? = readBundledDefaultYaml()
}
