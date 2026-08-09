package com.luminaflex.engine.platform

data class RdpConnectOptions(
    val host: String,
    val port: Int = 3389,
    val username: String,
    val password: String,
    val domain: String? = null,
    val width: Int = 1920,
    val height: Int = 1080,
)
