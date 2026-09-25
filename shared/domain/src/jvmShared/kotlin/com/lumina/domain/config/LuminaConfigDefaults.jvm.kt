package com.lumina.domain.config

internal actual fun readPlatformEnv(name: String): String? = System.getenv(name)
