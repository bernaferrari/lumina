package com.lumina.ui.viewmodel

/** A JVM `SecurityException` (the platform refused access). Kotlin/Native has no such type. */
internal expect fun Throwable.isPlatformSecurityDenial(): Boolean
