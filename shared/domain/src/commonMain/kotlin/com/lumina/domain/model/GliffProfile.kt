package com.lumina.domain.model

import kotlinx.serialization.Serializable

/** Persisted connection details; the password belongs in the credential vault. */
@Serializable
data class GliffProfile(
    val host: String,
    val port: Int = 22,
    val username: String,
    val hostKeyAlgorithm: String,
    val hostKeyFingerprint: String,
    val softwareCapture: Boolean = false,
)
