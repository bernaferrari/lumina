package com.lumina.engine.protocol

/**
 * One host idle-but-healthy heartbeat, recorded as an individual EVENT the
 * moment the engine receives it — before any equal-value container can drop
 * it. Consecutive heartbeats from a static desktop are IDENTICAL
 * [com.lumina.domain.model.StreamMetrics] values (all-zero measurements plus
 * the statement flag), and a MutableStateFlow suppresses equal values, so a
 * flag riding the metrics state alone cannot prove receipt; the engine
 * therefore relays every heartbeat on a dedicated never-conflated flow
 * ([ProtocolEngine.observeHostIdle]) and stamps this record as it emits.
 *
 * - [sequence] is monotonic per engine, across sessions.
 * - [receivedAtMs] is the engine-side monotonic receipt time. It has its own
 *   origin, so it is for ordering/diagnostics only — consumers stamp their
 *   own session clock when they collect the event.
 * - [sessionGeneration] is the connection generation the heartbeat belonged
 *   to; a consumer watching a different (replacement) generation must not
 *   let it refresh its state.
 */
data class HostIdleObservation(val sequence: Long, val receivedAtMs: Long, val sessionGeneration: Long)
