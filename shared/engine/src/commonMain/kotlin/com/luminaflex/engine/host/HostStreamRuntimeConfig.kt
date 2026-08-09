package com.luminaflex.engine.host

data class HostStreamRuntimeConfig(
    val maxWidth: Int = 1920,
    val maxHeight: Int = 1080,
    val bitrateKbps: Int = 12_000,
    val maxFps: Int = 60,
)
