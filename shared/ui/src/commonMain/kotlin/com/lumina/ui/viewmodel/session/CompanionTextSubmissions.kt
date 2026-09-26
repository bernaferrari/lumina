package com.lumina.ui.viewmodel.session

import com.lumina.engine.protocol.COMPANION_MAX_TEXT_BYTES

/**
 * The session-owned bookkeeping for submitted remote text (N03): one bounded
 * map keyed by composer target, holding every submission that has not been
 * trimmed as resolved history. The keyboard composable only presents these
 * records — it owns none of them, so pending text survives closing and
 * reopening the panel.
 */
enum class SessionTextRoute {
    /** Companion action (`paste_text`): correlated, acknowledged by the host's echo. */
    COMPANION,

    /** Literal input events: no application-level acknowledgment exists. */
    LITERAL,
}

/**
 * Delivery state of one submission. Terminal states ([Failed], [Delivered])
 * are resolved: they may be trimmed to bound memory, but never while an
 * unresolved record would have to be dropped instead.
 */
sealed interface SessionTextDeliveryState {
    /** Dispatch is in flight; the correlated host response has not arrived. */
    data object Sending : SessionTextDeliveryState

    /**
     * Sent on a transport without an application-level acknowledgment. Not a
     * failure: the UI shows it as sent-quiet and offers an explicit
     * "Send again" with a duplicate-delivery hint, never a Retry-as-failed.
     */
    data object SentUnacknowledged : SessionTextDeliveryState

    /** The host's operation-id echo acknowledged this exact submission. */
    data object Delivered : SessionTextDeliveryState

    /** The host or transport reported failure; [reason] explains what happened. */
    data class Failed(val reason: String) : SessionTextDeliveryState
}

/** Whether a record's outcome is settled: it may be trimmed, never urgently awaited. */
internal val SessionTextDeliveryState.isResolved: Boolean
    get() = this !is SessionTextDeliveryState.Sending && this !is SessionTextDeliveryState.SentUnacknowledged

data class SessionTextSubmission(
    /** Correlation id echoed by the host; a retry always carries a fresh one. */
    val opId: String,
    val text: String,
    val route: SessionTextRoute,
    val state: SessionTextDeliveryState,
    /**
     * The focused-window identity this paste was bound to at submit time
     * (address + host generation). A retry re-sends to THIS captured target —
     * never silently retargeted to whatever is focused later.
     */
    val expectedTarget: String? = null,
    val expectedGeneration: Long? = null,
)

/** Bounded bookkeeping: a stuck target or a paste-happy user cannot grow it without end. */
internal val MAX_TEXT_SUBMISSION_TARGETS = 16
internal val MAX_TEXT_SUBMISSIONS_PER_TARGET = 8

/** The literal route's own bound, mirroring the Sunshine text batch encoder. */
internal val LITERAL_MAX_TEXT_BYTES = 16 * 1024

/**
 * Append one submission for [target], keeping order and both bounds. Resolved
 * records trim oldest-first; an unresolved record is only ever dropped when
 * the per-target bound leaves no alternative (callers gate submissions with
 * [textSubmissionCapacityReason] first, so that path stays unreachable).
 */
internal fun recordTextSubmission(
    records: Map<String, List<SessionTextSubmission>>,
    target: String,
    submission: SessionTextSubmission,
): Map<String, List<SessionTextSubmission>> {
    val existing = records[target].orEmpty()
    val kept = if (existing.size >= MAX_TEXT_SUBMISSIONS_PER_TARGET) {
        val trimAt = existing.indexOfFirst { it.state.isResolved }
        existing.toMutableList().apply { removeAt(if (trimAt >= 0) trimAt else 0) }
    } else {
        existing
    }
    var bounded = records + (target to kept + submission)
    while (bounded.size > MAX_TEXT_SUBMISSION_TARGETS) {
        // Evict only targets whose records are ALL resolved — never one still
        // holding unresolved work; the capacity gate makes the fallback
        // (dropping the oldest key outright) unreachable in practice.
        val evictable = bounded.entries.firstOrNull { (_, list) -> list.all { it.state.isResolved } }?.key
        bounded -= (evictable ?: bounded.keys.first())
    }
    return bounded
}

/**
 * An acknowledgment settles exactly the record whose operation id matches — a
 * late ack for one submission can never settle another. The record stays as
 * resolved [SessionTextDeliveryState.Delivered] history (shown behind the
 * activity toggle) instead of vanishing; trimming keeps memory bounded.
 */
internal fun acknowledgeTextSubmission(
    records: Map<String, List<SessionTextSubmission>>,
    target: String,
    opId: String,
): Map<String, List<SessionTextSubmission>> {
    val existing = records[target] ?: return records
    val remaining = existing.map {
        if (it.opId == opId) it.copy(state = SessionTextDeliveryState.Delivered) else it
    }
    if (remaining == existing) return records
    return records + (target to remaining)
}

/** A terminal response arrived that was not this record's acknowledgment: quiet-sent it. */
internal fun markTextSentUnacknowledged(
    records: Map<String, List<SessionTextSubmission>>,
    target: String,
    opId: String,
): Map<String, List<SessionTextSubmission>> {
    val existing = records[target] ?: return records
    val remaining = existing.map {
        if (it.opId == opId && it.state == SessionTextDeliveryState.Sending) {
            it.copy(state = SessionTextDeliveryState.SentUnacknowledged)
        } else {
            it
        }
    }
    if (remaining == existing) return records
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

/** Remove one record — used after Edit pulls its text back into the draft, or Discard. */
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
 * Capacity gate run BEFORE a submission is sent (so a rejection never clears
 * the composer's draft): null when the submission may be recorded, otherwise
 * an actionable reason. A target at the per-target bound only rejects when
 * trimming could not free a slot without dropping unresolved work; the map
 * bound only rejects when no fully-resolved target can be evicted instead.
 */
internal fun textSubmissionCapacityReason(records: Map<String, List<SessionTextSubmission>>, target: String): String? {
    val existing = records[target].orEmpty()
    if (existing.size >= MAX_TEXT_SUBMISSIONS_PER_TARGET && existing.all { !it.state.isResolved }) {
        return "Delivery history is full - clear or retry older messages first."
    }
    if (target !in records &&
        records.size >= MAX_TEXT_SUBMISSION_TARGETS &&
        records.values.none { list -> list.all { it.state.isResolved } }
    ) {
        return "Delivery history is full for too many destinations - clear or retry older messages first."
    }
    return null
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

/**
 * The literal route's own pre-validation (16 KiB, matching the Sunshine text
 * batch encoder): runs BEFORE the draft is cleared, so an oversized literal
 * submission is refused loudly instead of silently dropping the text.
 */
internal fun literalTextLimitReason(text: String): String? = if (text.encodeToByteArray().size > LITERAL_MAX_TEXT_BYTES) {
    "Text is too long to type at once (limit $LITERAL_MAX_TEXT_BYTES bytes). Shorten it and try again."
} else {
    null
}

/**
 * Viewer-facing reason when the host rejects a paste because the window it was
 * bound to is no longer the focused destination. Names the current target so
 * the user can re-target explicitly (Edit pulls the text into the composer;
 * resubmitting captures the new focused window).
 */
internal fun staleDestinationReason(currentTarget: String?): String = if (currentTarget.isNullOrBlank()) {
    "The destination changed - no window is confirmed as focused. Edit the text and send it again."
} else {
    "The destination changed - $currentTarget is focused now. Edit the text to send it there."
}
