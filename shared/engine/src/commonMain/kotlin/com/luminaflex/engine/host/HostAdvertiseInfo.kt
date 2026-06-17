package com.luminaflex.engine.host

data class HostAdvertiseInfo(
    val hostId: String,
    val name: String,
    val port: Int = 4433,
    val platform: String,
)