package com.luminaflex.domain.platform

/**
 * iOS actual: no-op. The config lives inside the app's sandboxed container, whose
 * permissions the OS already restricts to the owning app — there is no POSIX chmod
 * surface to tighten here.
 */
internal actual fun restrictConfigFilePermissions(absolutePath: String) = Unit
