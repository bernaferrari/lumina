package com.lumina.ui.viewmodel.session

import com.lumina.engine.protocol.COMPANION_MAX_TEXT_BYTES

/**
 * The session-owned bookkeeping for submitted remote text (N03): one bounded
 * map keyed by composer target, holding every submission that has not been
 * proven delivered. The keyboard composable only presents these records — it
 * owns none of them, so pending text survives closing and reopening the panel.
 */
enum class SessionTextRoute {
    /** Companion action (`paste_text`): correlated, acknowledged by the host's echo. */
    COMPANION,

    /** Literal input events: no application-level acknowledgment exists. */
    LITERAL,
}

/** Delivery state of one submission. An acknowledgment clears the record instead. */
sealed interface SessionTextDeliveryState {
    /**
     * Sent on a transport without an application-level acknowledgment. Not a
     * failure: the UI shows it as sent-quiet and offers an explicit
     * "Send again" with a duplicate-delivery hint, never a Retry-as-failed.
     */
    data object SentUnacknowledged : SessionTextDeliveryState

    /** The host or transport reported failure; [reason] explains what happened. */
    data class Failed(val reason: String) : SessionTextDeliveryState
}

data class SessionTextSubmission(
    /** Correlation id echoed by the host; a retry always carries a fresh one. */
    val opId: String,
    val text: String,
    val route: SessionTextRoute,
    val state: SessionTextDeliveryState,
)

/** Bounded bookkeeping: a stuck target or a paste-happy user cannot grow it without end. */
internal val MAX_TEXT_SUBMISSION_TARGETS = 16
internal val MAX_TEXT_SUBMISSIONS_PER_TARGET = 8

/** Append one submission for [target], keeping order and both bounds. */
internal fun recordTextSubmission(
    records: Map<String, List<SessionTextSubmission>>,
    target: String,
    submission: SessionTextSubmission,
): Map<String, List<SessionTextSubmission>> {
    val existing = records[target].orEmpty()
    val kept = if (existing.size >= MAX_TEXT_SUBMISSIONS_PER_TARGET) existing.drop(1) else existing
    var bounded = records + (target to kept + submission)
    while (bounded.size > MAX_TEXT_SUBMISSION_TARGETS) {
        bounded -= bounded.keys.first()
    }
    return bounded
}

/**
 * An acknowledgment clears exactly the record whose operation id matches — a
 * late ack for one submission can never clear another.
 */
internal fun acknowledgeTextSubmission(
    records: Map<String, List<SessionTextSubmission>>,
    target: String,
    opId: String,
): Map<String, List<SessionTextSubmission>> {
    val existing = records[target] ?: return records
    val remaining = existing.filterNot { it.opId == opId }
    when {
        remaining == existing -> return records
        // The last record for a target drops the entry entirely.
        remaining.isEmpty() -> return records - target
    }
    return records + (target to remaining)
}

internal fun failTextSubmission(
    records: Map<String, List<SessionTextSubmission>>,
    target: String,
    opId: String,
    reason: String,
): Map<String, List<SessionTextSubmission>> = records + (
    target to (records[target].orEmpty()).map {
        if (it.opId == opId) it.copy(state = SessionTextDeliveryState.Failed(reason)) else it
    }
    )

/** Remove one record — used after Edit pulls its text back into the draft. */
internal fun dismissTextSubmission(
    records: Map<String, List<SessionTextSubmission>>,
    target: String,
    opId: String,
): Map<String, List<SessionTextSubmission>> {
    val existing = records[target] ?: return records
    val remaining = existing.filterNot { it.opId == opId }
    return if (remaining.isEmpty()) records - target else records + (target to remaining)
}

/**
 * Client-side pre-validation aligned with the shared wire limit: null when the
 * text may be submitted, otherwise a clear reason carrying the exact limit.
 */
internal fun companionTextLimitReason(text: String): String? = if (text.encodeToByteArray().size > COMPANION_MAX_TEXT_BYTES) {
    "Text is too long for the computer (limit $COMPANION_MAX_TEXT_BYTES bytes). Shorten it and try again."
} else {
    null
}
