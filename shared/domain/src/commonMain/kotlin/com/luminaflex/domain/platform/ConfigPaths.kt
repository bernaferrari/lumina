package com.luminaflex.domain.platform

/** Absolute path to the persisted Lumina JSON config file on this platform. */
expect fun resolveConfigFilePath(): String

/** Separate from config.json so trust-record replacement is one atomic file operation. */
fun resolveDeviceTrustFilePath(): String = "${resolveConfigFilePath()}.trusted-devices"
