package com.luminaflex.engine.rust

/**
 * Shared FFI error/message helpers used by JVM and iOS [RustEngineBridge] implementations
 * to reduce platform drift at the UniFFI boundary.
 */
object RustBridgeErrorMapping {
    fun humanizeFfiFailure(message: String?, fallback: String = "Rust engine error"): String {
        val m = message?.trim().orEmpty()
        if (m.isEmpty()) return fallback
        return when {
            m.contains("cert", ignoreCase = true) && m.contains("trust", ignoreCase = true) ->
                "Host certificate is not trusted"
            m.contains("timeout", ignoreCase = true) ->
                "Connection timed out"
            m.contains("refused", ignoreCase = true) ->
                "Connection refused"
            m.contains("unreachable", ignoreCase = true) ->
                "Host unreachable"
            else -> m
        }
    }

    fun isReconnectableFailure(message: String?): Boolean {
        val m = message?.lowercase().orEmpty()
        return m.contains("timeout") ||
            m.contains("timed out") ||
            m.contains("connection") ||
            m.contains("network") ||
            m.contains("offline") ||
            m.contains("unreachable") ||
            m.contains("reset")
    }
}
