package com.luminaflex.domain.config

import platform.Foundation.NSProcessInfo

internal actual fun readPlatformEnv(name: String): String? =
    NSProcessInfo.processInfo.environment[name] as? String