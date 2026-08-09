package com.luminaflex.eventlog

import kotlinx.serialization.Serializable

/**
 * One JSONL line in [InteractionLogger]'s log file — structured for LLM / analytics pipelines.
 *
 * Example:
 * `{"ts":"2026-06-17T12:00:00.123Z","kind":"enter","surface":"screen.session","host_id":"mac-1","attrs":{"host_id":"mac-1"}}`
 */
@Serializable
enum class InteractionKind {
    ENTER,
    EXIT,
    ACTION,
    LIFECYCLE,
    STATE,
}

@Serializable
data class InteractionEvent(
    val ts: String,
    val kind: InteractionKind,
    val surface: String,
    val action: String? = null,
    val sessionId: String? = null,
    val hostId: String? = null,
    val attrs: Map<String, String> = emptyMap(),
)
