package com.luminaflex.domain.config

internal actual fun readPlatformEnv(name: String): String? = System.getenv(name)
